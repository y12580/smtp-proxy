package com.example.smtpproxy.auth;

import lombok.Data;

@Data
public class AuthResult {
    private final String upstreamUsername;
    private final String upstreamPassword;
    private final String mode;
}
