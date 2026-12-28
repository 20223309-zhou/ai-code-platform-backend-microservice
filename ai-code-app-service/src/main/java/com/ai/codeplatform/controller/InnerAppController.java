package com.ai.codeplatform.controller;

import com.ai.codeplatform.ai.model.entity.App;
import com.ai.codeplatform.annotation.InnerApi;
import com.ai.codeplatform.service.AppService;
import jakarta.annotation.Resource;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;


@InnerApi
@RestController
@RequestMapping("/inner/app")
public class InnerAppController{
    @Resource
    private AppService appService;
    /**
     * 更新app
     * @param app
     * @return
     */
    @PutMapping("/update")
    public boolean updateApp(@RequestBody App app) {
        return appService.updateById(app);
    }

    /**
     * 逻辑删除用户时清理其名下应用数据（应用、对话历史、附件、本地/COS 资源）。
     */
    @DeleteMapping("/user/{userId}/purge")
    @CacheEvict(value = "good_app_page", allEntries = true)
    public boolean purgeUserData(@PathVariable Long userId) {
        return appService.purgeByUserId(userId);
    }
}
