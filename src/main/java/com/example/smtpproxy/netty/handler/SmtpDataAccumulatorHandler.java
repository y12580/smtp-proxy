package com.example.smtpproxy.netty.handler;

import com.example.smtpproxy.session.SmtpSession;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import lombok.extern.slf4j.Slf4j;

import java.util.function.BiConsumer;

/**
 * Raw-byte DATA phase handler. Replaces the line-based frame decoder while
 * the session is in DATA_RECEIVING state, accumulating bytes until the SMTP
 * end-of-data marker "\r\n.\r\n" is detected.
 *
 * On terminator detection it:
 *  1. Strips the trailing "\r\n.\r\n"
 *  2. Calls the completion callback with the raw mail bytes
 *  3. Removes itself from the pipeline and re-adds the original frame decoder
 */
@Slf4j
public class SmtpDataAccumulatorHandler extends ChannelInboundHandlerAdapter {

    private static final byte[] TERMINATOR = "\r\n.\r\n".getBytes();

    private final SmtpSession session;
    private final int maxBytes;
    private final BiConsumer<ChannelHandlerContext, byte[]> onComplete;
    private final BiConsumer<ChannelHandlerContext, String> onError;

    private CompositeByteBuf accumulator;

    public SmtpDataAccumulatorHandler(SmtpSession session, int maxBytes,
            BiConsumer<ChannelHandlerContext, byte[]> onComplete,
            BiConsumer<ChannelHandlerContext, String> onError) {
        this.session = session;
        this.maxBytes = maxBytes;
        this.onComplete = onComplete;
        this.onError = onError;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        accumulator = ctx.alloc().compositeBuffer();
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (!(msg instanceof ByteBuf buf)) {
            ctx.fireChannelRead(msg);
            return;
        }

        try {
            accumulator.addComponent(true, buf.retain());

            if (accumulator.readableBytes() > maxBytes) {
                onError.accept(ctx, "552 Message size exceeds fixed maximum message size");
                restore(ctx);
                return;
            }

            if (endsWithTerminator(accumulator)) {
                // Strip trailing \r\n.\r\n
                int dataLen = accumulator.readableBytes() - TERMINATOR.length;
                byte[] stuffed = new byte[dataLen];
                accumulator.getBytes(0, stuffed);
                // RFC 5321 §4.5.2: reverse dot-stuffing — remove the extra '.' the client
                // prepended to lines beginning with '.', so downstream sees the original content.
                byte[] data = dotUnstuff(stuffed);
                log.debug("DATA complete: {} bytes (unstuffed from {}) session={}", data.length, dataLen, session.getSessionId());
                restore(ctx);
                onComplete.accept(ctx, data);
            }
        } finally {
            buf.release();
        }
    }

    private boolean endsWithTerminator(CompositeByteBuf buf) {
        int len = buf.readableBytes();
        if (len < TERMINATOR.length) return false;
        int offset = len - TERMINATOR.length;
        for (int i = 0; i < TERMINATOR.length; i++) {
            if (buf.getByte(offset + i) != TERMINATOR[i]) return false;
        }
        return true;
    }

    /**
     * RFC 5321 §4.5.2 dot-unstuffing: the client prefixes a '.' to any line
     * that begins with '.'. We reverse that here so the rest of the pipeline
     * (MIME processor, relay) works with the original message content.
     */
    static byte[] dotUnstuff(byte[] data) {
        // Fast path: if no line starts with ".." there is nothing to unstuff.
        boolean needsUnstuff = false;
        for (int i = 0; i < data.length - 1; i++) {
            if (data[i] == '.' && data[i + 1] == '.'
                    && (i == 0 || (data[i - 1] == '\n'))) {
                needsUnstuff = true;
                break;
            }
        }
        if (!needsUnstuff) return data;

        byte[] out = new byte[data.length];
        int w = 0;
        int i = 0;
        while (i < data.length) {
            // At the start of a line (i==0 or previous char was '\n'), skip one leading '.'
            boolean lineStart = (i == 0) || (i > 0 && data[i - 1] == '\n');
            if (lineStart && data[i] == '.' && i + 1 < data.length && data[i + 1] == '.') {
                i++; // skip the extra '.'
            }
            out[w++] = data[i++];
        }
        // Trim to actual written length
        if (w == data.length) return out;
        byte[] trimmed = new byte[w];
        System.arraycopy(out, 0, trimmed, 0, w);
        return trimmed;
    }

    private void restore(ChannelHandlerContext ctx) {
        accumulator.release();
        accumulator = null;
        ctx.pipeline().remove(this);
        // Re-add the line frame decoder that was removed when DATA started
        ctx.pipeline().addBefore("smtpHandler", "frameDecoder",
            new io.netty.handler.codec.DelimiterBasedFrameDecoder(
                8 * 1024 * 1024,
                io.netty.handler.codec.Delimiters.lineDelimiter()));
        ctx.pipeline().addBefore("smtpHandler", "stringDecoder",
            new io.netty.handler.codec.string.StringDecoder(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        if (accumulator != null) {
            accumulator.release();
            accumulator = null;
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.error("DATA accumulator error session={}", session.getSessionId(), cause);
        restore(ctx);
        ctx.fireExceptionCaught(cause);
    }
}
