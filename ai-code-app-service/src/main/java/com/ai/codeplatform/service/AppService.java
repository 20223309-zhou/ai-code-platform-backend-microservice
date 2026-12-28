package com.ai.codeplatform.service;

import com.ai.codeplatform.ai.model.dto.app.AppAddRequest;
import com.ai.codeplatform.ai.model.dto.app.AppQueryRequest;
import com.ai.codeplatform.ai.model.entity.User;
import com.ai.codeplatform.ai.model.vo.AppVO;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.service.IService;
import com.ai.codeplatform.ai.model.entity.App;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.multipart.MultipartFile;
import reactor.core.publisher.Flux;

import java.util.List;

/**
 * 应用 服务层。
 *
 * @author Administrator
 */
public interface AppService extends IService<App> {
    /**
     * 创建应用
     * @param appAddRequest 创建应用请求
     * @param request 请求
     * @param initPrompt 初始提示
     * @return 应用id
     */
    App createApp(AppAddRequest appAddRequest, HttpServletRequest request, String initPrompt);

    /**
     * 获取应用视图对象
     * @param app 应用
     * @return 应用视图对象
     */
    AppVO getAppVO(App app);

    /**
     * 获取查询条件
     * @param appQueryRequest 查询条件
     * @return 查询条件
     */
    QueryWrapper getQueryWrapper(AppQueryRequest appQueryRequest);

    /**
     * 获取应用视图对象列表
     * @param appList 应用列表
     * @return 应用视图对象列表
     */
    List<AppVO> getAppVOList(List<App> appList);

    /**
     * 聊天生成代码
     * @param appId 应用id
     * @param message 消息
     * @param loginUser 登录用户
     * @return 代码
     */
    Flux<String> chatToGenCode(Long appId, String message, String modelName, User loginUser, MultipartFile[]  files);

    /**
     * 聊天生成代码（支持复用方案阶段已上传的图片 URL）。
     */
    Flux<String> chatToGenCode(Long appId, String message, String modelName, User loginUser,
                               MultipartFile[] files, List<String> imageUrls);

    /**
     * 聊天生成代码（按模型引用，支持平台模型与用户自定义模型配置）。
     */
    Flux<String> chatToGenCode(Long appId, String message, com.ai.codeplatform.ai.model.ModelRef modelRef,
                               User loginUser, MultipartFile[] files, List<String> imageUrls);

    /**
     * 部署应用
     * @param appId 应用id
     * @param loginUser 登录用户
     * @return 部署结果
     */
    String deployApp(Long appId, User loginUser);


    /**
     * 创建应用模板
     * @param templateId 模板id
     * @return 应用id
     */
    Long forkTemplate(Long templateId, User loginUser);

    /**
     * 逻辑删除用户时清理该用户名下的全部应用数据（应用 / 历史 / 附件 / 外部资源）。
     * 由用户服务通过内部接口调用。
     */
    boolean purgeByUserId(Long userId);
}
