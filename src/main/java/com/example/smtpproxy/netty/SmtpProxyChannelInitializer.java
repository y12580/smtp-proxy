package com.example.smtpproxy.netty;

import com.example.smtpproxy.config.SmtpProxyProperties;
import com.example.smtpproxy.netty.handler.SmtpSessionHandler;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.DelimiterBasedFrameDecoder;
import io.netty.handler.codec.Delimiters;
import io.netty.handler.timeout.IdleStateHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

@Component
@RequiredArgsConstructor
public class SmtpProxyChannelInitializer extends ChannelInitializer<SocketChannel> {

    private final SmtpSessionHandler smtpSessionHandler;
    private final SmtpProxyProperties properties;

    @Override
    protected void initChannel(SocketChannel ch) {
        ChannelPipeline pipeline = ch.pipeline();
        int idleTimeout = properties.getServer().getIdleTimeoutSeconds();

        pipeline.addLast("idle", new IdleStateHandler(idleTimeout, 0, 0, TimeUnit.SECONDS));
        pipeline.addLast("frameDecoder", new DelimiterBasedFrameDecoder(8 * 1024 * 1024, Delimiters.lineDelimiter()));
        pipeline.addLast("stringDecoder", new io.netty.handler.codec.string.StringDecoder(StandardCharsets.UTF_8));
        pipeline.addLast("responseEncoder", SmtpResponseEncoder.INSTANCE);
        pipeline.addLast("smtpHandler", smtpSessionHandler);
    }
}
