package io.github.jiangood.docker.admin.service;

import io.github.jiangood.openadmin.framework.auth.LoginTool;
import io.github.jiangood.openadmin.framework.config.security.LoginUser;
import org.springframework.stereotype.Service;

@Service
public class TaskUserService {

    public String currentTriggerUser() {
        try {
            LoginUser user = LoginTool.getUser();
            return user == null ? "SYSTEM" : user.getUsername();
        } catch (Exception e) {
            return "SYSTEM";
        }
    }
}
