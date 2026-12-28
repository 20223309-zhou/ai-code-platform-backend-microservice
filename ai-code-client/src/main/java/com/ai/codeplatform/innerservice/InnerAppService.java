package com.ai.codeplatform.innerservice;

import com.ai.codeplatform.ai.model.entity.App;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;

@FeignClient(value = "ai-code-app", path = "/api/inner/app")
public interface InnerAppService {
    // 更新应用表
    @PutMapping("/update")
    boolean updateApp(@RequestBody App app);

    // 逻辑删除用户时级联清理其名下的应用、对话历史、附件与外部资源
    @DeleteMapping("/user/{userId}/purge")
    boolean purgeUserData(@PathVariable("userId") Long userId);
}
