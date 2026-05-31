package com.example.smtpproxy.netty;

import com.example.smtpproxy.config.SmtpProxyProperties;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelOption;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class SmtpProxyServer {

    private final NioEventLoopGroup bossGroup;
    private final NioEventLoopGroup workerGroup;
    private final SmtpProxyProperties properties;
    private final SmtpProxyChannelInitializer channelInitializer;

    private Channel serverChannel;

    @PostConstruct
    public void start() throws InterruptedException {
        SmtpProxyProperties.Server serverConfig = properties.getServer();
        ServerBootstrap bootstrap = new ServerBootstrap()
            .group(bossGroup, workerGroup)
            .channel(NioServerSocketChannel.class)
            .option(ChannelOption.SO_BACKLOG, 128)
            .option(ChannelOption.SO_REUSEADDR, true)
            .childOption(ChannelOption.SO_KEEPALIVE, true)
            .childOption(ChannelOption.TCP_NODELAY, true)
            .childHandler(channelInitializer);

        serverChannel = bootstrap.bind(serverConfig.getBindAddress(), serverConfig.getPort())
            .sync()
            .channel();

        log.info("SMTP proxy server started on {}:{}", serverConfig.getBindAddress(), serverConfig.getPort());
    }

    @PreDestroy
    public void stop() {
        if (serverChannel != null) {
            serverChannel.close().syncUninterruptibly();
        }
        log.info("SMTP proxy server stopped");
    }
}
