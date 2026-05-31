package com.example.smtpproxy.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.example.smtpproxy.config.SmtpProxyProperties;
import lombok.RequiredArgsConstructor;

@Configuration
@RequiredArgsConstructor
public class AttachmentWebConfig implements WebMvcConfigurer {

    private final SmtpProxyProperties properties;

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        String basePath = properties.getAttachment().getStorage().getLocal().getBasePath();
        String absolutePath = basePath.startsWith("./")
            ? "file:" + System.getProperty("user.dir") + basePath.substring(1) + "/"
            : "file:" + basePath + "/";

        registry.addResourceHandler("/attachments/**")
            .addResourceLocations(absolutePath);
    }
}
