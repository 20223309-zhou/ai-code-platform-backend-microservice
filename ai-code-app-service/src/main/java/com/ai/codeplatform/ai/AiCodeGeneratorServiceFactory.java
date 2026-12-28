package com.ai.codeplatform.ai;

import cn.hutool.core.util.StrUtil;
import com.ai.codeplatform.ai.guardrail.PromptSafetyInputGuardrail;
import com.ai.codeplatform.ai.memory.SynchronizedChatMemory;
import com.ai.codeplatform.ai.model.ModelInstanceResolver;
import com.ai.codeplatform.ai.model.ModelRef;
import com.ai.codeplatform.ai.tools.*;
import com.ai.codeplatform.exception.BusinessException;
import com.ai.codeplatform.exception.ErrorCode;
import com.ai.codeplatform.ai.model.enums.CodeGenTypeEnum;
import com.ai.codeplatform.ai.model.enums.ModelEnum;
import com.ai.codeplatform.service.ChatHistoryOriginalService;
import com.ai.codeplatform.utils.SpringContextUtil;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.rag.RetrievalAugmentor;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.skills.Skills;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;


@Slf4j
@Configuration
public class AiCodeGeneratorServiceFactory {

    /**
     * 注接口而非具体类：实际 Bean 是 CompressingChatMemoryStore（压缩 + 写入容错），
     * 内部委托 RedisChatMemoryStore。
     */
    @Resource
    private ChatMemoryStore chatMemoryStore;

    @Resource
    private ChatHistoryOriginalService chatHistoryOriginalService;

    @Resource
    private ToolManager toolManager;

    /**
     * RAG 检索增强器。
     * 可空：{@code app.rag.enabled=false} 时整条 RAG 链（embeddingModel / retriever /
     * augmentor）都不会创建 —— 典型场景是老系统的 glibc < 2.27 加载不了 onnxruntime 原生库。
     * 此时 {@link #withRag} 会跳过设置，AI 服务照常工作，只是没有知识库检索。
     */
    @Autowired(required = false)
    private RetrievalAugmentor retrievalAugmentor;

    @Resource
    private Skills skills;

    @Resource
    private SearchImageTool searchImageTool;

    @Resource
    private GenerateLogoTool generateLogoTool;

    @Resource
    private ModelInstanceResolver modelInstanceResolver;
    /**
     * AI 服务实例缓存
     */
    private final Cache<String, AiCodeGeneratorService> serviceCache = Caffeine.newBuilder()
            .maximumSize(1000)
            .expireAfterWrite(Duration.ofMinutes(30))
            .expireAfterAccess(Duration.ofMinutes(10))
            //记录缓存淘汰日志
            .removalListener((key, value, cause) -> {
                log.debug("AI 服务实例被移除，缓存键: {}, 原因: {}", key, cause);
            })
            .build();

    /**
     * 对话记忆缓存：按 appId 共享（与生成类型、所选模型无关），保证切换模型时上下文连续。
     * 使用 Caffeine 有界缓存，避免 {@code ConcurrentHashMap} 永不清理导致的内存泄漏；
     * 记忆本体持久化在 Redis(chatMemoryStore)，实例被淘汰后可按需重新加载。
     * 与单体 v4.9 保持一致：{@link #addUserImagesToMemory} 需要拿到「该 appId 正在使用的那个
     * ChatMemory 实例」，否则往新实例里加图片不会影响本次调用使用的记忆。
     */
    private final Cache<Long, ChatMemory> memoryCache = Caffeine.newBuilder()
            .maximumSize(1000)
            .expireAfterAccess(Duration.ofMinutes(30))
            .removalListener((key, value, cause) -> log.debug("对话记忆被移除，appId: {}, 原因: {}", key, cause))
            .build();

    /**
     * 换方案时失效该 appId 的本地服务与记忆缓存，
     * 使下一轮重建 AiService 时从清空后的 Redis / DB 重新加载上下文。
     */
    public void evictAppCache(long appId) {
        memoryCache.invalidate(appId);
        String prefix = appId + "_";
        List<String> keys = serviceCache.asMap().keySet().stream()
                .filter(key -> key.startsWith(prefix))
                .toList();
        if (!keys.isEmpty()) {
            serviceCache.invalidateAll(keys);
        }
    }

    /**
     * 根据 appId 获取服务（带缓存）这个方法是为了兼容历史逻辑
     */
    public AiCodeGeneratorService getAiCodeGeneratorService(long appId) {
        return getAiCodeGeneratorService(appId, CodeGenTypeEnum.HTML, ModelEnum.DEEP_SEEK.getModelName());
    }

    /**
     * 根据 appId 和代码生成类型获取服务（带缓存）
     */
    public AiCodeGeneratorService getAiCodeGeneratorService(long appId, CodeGenTypeEnum codeGenType, String modelName) {
        return getAiCodeGeneratorService(appId, codeGenType, ModelRef.platform(modelName));
    }

    /**
     * 根据 appId、代码生成类型与模型引用获取服务（带缓存）。
     * 自定义模型的缓存键包含 configId 与配置版本，避免与他人同名模型串用、改配置后复用旧实例。
     */
    public AiCodeGeneratorService getAiCodeGeneratorService(long appId, CodeGenTypeEnum codeGenType, ModelRef modelRef) {
        ModelRef effective = modelRef == null ? ModelRef.platform(ModelEnum.DEEP_SEEK.getModelName()) : modelRef;
        String cacheKey = buildCacheKey(appId, codeGenType, effective);
        return serviceCache.get(cacheKey, key -> createAiCodeGeneratorService(appId, codeGenType, effective));
    }

    /**
     * 在调用 AI 服务前，把用户消息中的图片注入到该 appId 的记忆中。
     * 由于 langchain4j 的 {@code @UserMessage UserMessage} 参数会被序列化为对象的 toString()，
     * 导致多模态内容（图片）丢失，因此图片改为通过记忆（ChatMemory）传入，
     * 文本仍通过 {@code @UserMessage String} 参数传入。
     *
     * @param appId       应用 ID
     * @param userMessage 包含图片的用户消息
     */
    public void addUserImagesToMemory(Long appId, UserMessage userMessage) {
        if (appId == null) {
            return;
        }
        ChatMemory chatMemory = memoryCache.getIfPresent(appId);
        if (chatMemory == null) {
            return;
        }
        List<Content> images = userMessage.contents().stream()
                .filter(content -> content instanceof ImageContent)
                .collect(Collectors.toList());
        if (!images.isEmpty()) {
            chatMemory.add(UserMessage.from(images));
        }
    }

    /**
     * 把「被中断的那半截回复」补进该 appId 的对话记忆。
     *
     * @param appId 应用 ID
     * @param text  已生成的 AI 文本（调用方负责带上中断标记）
     */
    public void appendAssistantTextToMemory(Long appId, String text) {
        if (appId == null || StrUtil.isBlank(text)) {
            return;
        }
        ChatMemory chatMemory = memoryCache.getIfPresent(appId);
        if (chatMemory == null) {
            // 记忆还没被加载（例如服务刚重启），下次请求会从数据库回放，不需要在这里兜底
            return;
        }
        try {
            chatMemory.add(AiMessage.from(text));
        } catch (Exception e) {
            log.warn("补写中断回复到对话记忆失败，appId: {}, 原因: {}", appId, e.toString());
        }
    }

    /**
     * 创建新的 AI 服务实例
     */
    private AiCodeGeneratorService createAiCodeGeneratorService(long appId, CodeGenTypeEnum codeGenType, ModelRef modelRef) {
        // 对话记忆按 appId 共享（与类型/模型无关），保证切换模型后上下文不丢
        ChatMemory chatMemory = getOrCreateChatMemory(appId);
        // 根据代码生成类型选择不同的模型配置
        return switch (codeGenType) {
            case VUE_PROJECT, REACT_PROJECT -> {
                // Vue / React 同属「工程模式」：需要全套文件工具 + 构建工具 + 技能，
                // 所以共用同一分支，差异只在系统提示词（由调用方方法决定）
                // 使用多例模式的 StreamingChatModel 解决并发问题
                StreamingChatModel reasoningStreamingChatModel = resolveStreamingChatModel(modelRef);
                yield withRag(AiServices.builder(AiCodeGeneratorService.class)
                        .streamingChatModel(reasoningStreamingChatModel)
                        .toolProvider(skills.toolProvider())
                        .chatMemoryProvider(memoryId -> chatMemory)
                        .tools(toolManager.getAllTools())
                        // 添加输入护轨
                        .inputGuardrails(new PromptSafetyInputGuardrail())
                        .hallucinatedToolNameStrategy(toolExecutionRequest -> ToolExecutionResultMessage.from(
                                toolExecutionRequest, "Error: there is no tool called " + toolExecutionRequest.name()
                        )))
                        .build();
            }
            case HTML -> {
                // 使用多例模式的 StreamingChatModel 解决并发问题
                StreamingChatModel openAiStreamingChatModel = resolveStreamingChatModel(modelRef);
                yield withRag(AiServices.builder(AiCodeGeneratorService.class)
                        .chatModel(resolveChatModel(modelRef))
                        .toolProvider(skills.toolProvider())
                        .streamingChatModel(openAiStreamingChatModel)
                        .chatMemoryProvider(memoryId -> chatMemory)
                        .tools(new WebFetchTool(), new FileReadTool(),
                                new FileModifyTool(), searchImageTool, generateLogoTool)
                        // 添加输入护轨
                        .inputGuardrails(new PromptSafetyInputGuardrail()))
                        .build();
            }
            case MULTI_FILE -> {
                // 使用多例模式的 StreamingChatModel 解决并发问题
                StreamingChatModel multiStreamingChatModel = resolveStreamingChatModel(modelRef);
                yield withRag(AiServices.builder(AiCodeGeneratorService.class)
                        .chatModel(resolveChatModel(modelRef))
                        .toolProvider(skills.toolProvider())
                        .streamingChatModel(multiStreamingChatModel)
                        .chatMemoryProvider(memoryId -> chatMemory)
                        .tools(new WebFetchTool(), new FileReadTool(),
                                new FileModifyTool(), new FileWriteTool(),
                                searchImageTool, generateLogoTool)
                        // 添加输入护轨
                        .inputGuardrails(new PromptSafetyInputGuardrail()))
                        .build();
            }
            default -> throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "不支持的代码生成类型: " + codeGenType.getValue());
        };
    }

    /**
     * RAG 可用时挂上检索增强器，不可用时原样返回（AI 服务照常工作，只是不检索知识库）。
     * ⚠️ 不能写成 {@code .retrievalAugmentor(null)}：langchain4j 的 setter 内部是
     * {@code ensureNotNull(retrievalAugmentor, "retrievalAugmentor")}，传 null 会直接抛
     * {@code IllegalArgumentException}，所以只能在不存在时**不调用**该方法。
     */
    private AiServices<AiCodeGeneratorService> withRag(AiServices<AiCodeGeneratorService> builder) {
        if (retrievalAugmentor != null) {
            builder.retrievalAugmentor(retrievalAugmentor);
        }
        return builder;
    }

    /**
     * 获取（或创建）appId 对应的对话记忆。
     * 使用 Caffeine 的 {@code get(key, mappingFunction)}，保证并发下同一 appId 只加载一次历史，
     * 避免「切换模型/类型时重复加载历史导致消息重复」。
     * 注意：maxMessages 不能设得过大。记忆是「读全量 → 追加 → 全量写回」，窗口越大单次写入体积越大
     * （实测 200 条约 524KB），且每加一条都重写一次。写回前会把历史的读类工具结果压成摘要
     * （见 CompressingChatMemoryStore），但窗口本身仍不宜放大。
     */
    private ChatMemory getOrCreateChatMemory(long appId) {
        return memoryCache.get(appId, id -> {
            MessageWindowChatMemory delegate = MessageWindowChatMemory
                    .builder()
                    .id(id)
                    .chatMemoryStore(chatMemoryStore)
                    .maxMessages(200)
                    .build();
            // 串行化同一 appId 的读-改-写，避免并行工具调用期间互相覆盖 Redis 记忆
            ChatMemory chatMemory = new SynchronizedChatMemory(delegate);
            // 从数据库加载历史对话到记忆中（按 token 预算回放，保证语义主线不丢）
            chatHistoryOriginalService.loadOriginalChatHistoryToMemory(appId, chatMemory);
            return chatMemory;
        });
    }

    /**
     * 默认提供一个 Bean
     */
    @Bean
    public AiCodeGeneratorService aiCodeGeneratorService() {
        return getAiCodeGeneratorService(0L);
    }

    /**
     * 方案预选服务（创建应用前给用户挑设计方案）。
     * <p>
     * 刻意用单例 + plan 模型（{@code planChatModelPrototype}）+ 零装配（无 tools / 无 ChatMemory / 无 RAG）：
     * <ul>
     *   <li>方案阶段不能产生副作用，挂 tool 会让模型直接开始写文件</li>
     *   <li>不需要隔离并发 —— 一次调用只出几百 token，耗时 1~2 秒，频率极低</li>
     *   <li>必须是单例：每个 ChatModel 实例内部都会建一套线程池（非守护线程），
     *       每次请求 new 一个会持续泄漏线程</li>
     * </ul>
     * ⚠️ ChatModel 用**方法参数注入**而不是 {@code SpringContextUtil.getBean}：
     * 后者靠 ApplicationContextAware 写静态字段，Bean 创建顺序不保证，
     * 在本类初始化早期调用会拿到 null 并 NPE。参数注入由 Spring 解析依赖图，顺序天然正确。
     * prototype 的 Bean 在注入时创建一次，之后复用这一个实例 —— 正是单例方案服务需要的语义。
     */
    @Bean
    public AppPlanService appPlanService(@Qualifier("planChatModelPrototype") ChatModel planChatModel) {
        return AiServices.builder(AppPlanService.class)
                .chatModel(planChatModel)
                .inputGuardrails(new PromptSafetyInputGuardrail())
                .build();
    }

    /**
     * 按模型引用解析流式模型：自定义配置走 ModelInstanceResolver，平台模型走 prototype bean（未知回退 DeepSeek）。
     */
    private StreamingChatModel resolveStreamingChatModel(ModelRef modelRef) {
        if (modelRef.isCustom()) {
            return modelInstanceResolver.resolveStreaming(modelRef);
        }
        return switch (resolveModelEnum(modelRef.modelName())) {
            case DEEP_SEEK ->
                    SpringContextUtil.getBean("deepseekReasoningStreamingChatModelPrototype", StreamingChatModel.class);
            case GROK ->
                    SpringContextUtil.getBean("grokReasoningStreamingChatModelPrototype", StreamingChatModel.class);
            case CHAT_GPT ->
                    SpringContextUtil.getBean("chatgptReasoningStreamingChatModelPrototype", StreamingChatModel.class);
        };
    }

    /**
     * 按模型引用解析非流式模型；未知平台模型回退 DeepSeek。
     */
    private ChatModel resolveChatModel(ModelRef modelRef) {
        if (modelRef.isCustom()) {
            return modelInstanceResolver.resolveChat(modelRef);
        }
        return switch (resolveModelEnum(modelRef.modelName())) {
            case DEEP_SEEK -> SpringContextUtil.getBean("deepseekChatModelPrototype", ChatModel.class);
            case GROK -> SpringContextUtil.getBean("grokChatModelPrototype", ChatModel.class);
            case CHAT_GPT -> SpringContextUtil.getBean("chatgptChatModelPrototype", ChatModel.class);
        };
    }

    /**
     * 模型名 -> 枚举；为空或未知时回退默认模型 DeepSeek。
     */
    private ModelEnum resolveModelEnum(String modelName) {
        ModelEnum modelEnum = ModelEnum.getEnumByModelName(modelName);
        return modelEnum != null ? modelEnum : ModelEnum.DEEP_SEEK;
    }

    /**
     * 构建缓存键
     */
    private String buildCacheKey(long appId, CodeGenTypeEnum codeGenType, ModelRef modelRef) {
        return appId + "_" + codeGenType.getValue() + "_" + modelRef.cachePart();
    }

}
