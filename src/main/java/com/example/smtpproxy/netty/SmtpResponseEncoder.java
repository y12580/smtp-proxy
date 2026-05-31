package com.example.smtpproxy.netty;

import com.example.smtpproxy.session.SmtpResponse;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.MessageToByteEncoder;

import java.nio.charset.StandardCharsets;

@ChannelHandler.Sharable
public class SmtpResponseEncoder extends MessageToByteEncoder<SmtpResponse> {

    public static final SmtpResponseEncoder INSTANCE = new SmtpResponseEncoder();

    @Override
    protected void encode(ChannelHandlerContext ctx, SmtpResponse msg, ByteBuf out) {
        byte[] bytes = msg.encode().getBytes(StandardCharsets.UTF_8);
        out.writeBytes(bytes);
    }
}
