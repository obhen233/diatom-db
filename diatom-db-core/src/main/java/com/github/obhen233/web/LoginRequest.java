package com.github.obhen233.web;

/**
 * P13 Web 认证：{@code POST /api/login} 请求体（{@code {"user":"alice","password":"..."}}）。
 */
public final class LoginRequest {

    private String user;
    private String password;

    public String getUser() {
        return user;
    }

    public void setUser(String user) {
        this.user = user;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }
}
