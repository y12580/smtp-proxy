package com.example.smtpproxy.session;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
public class SmtpResponse {
    private final int code;
    private final List<String> lines;

    public static SmtpResponse of(int code, String message) {
        return new SmtpResponse(code, List.of(message));
    }

    public static SmtpResponse multiLine(int code, List<String> lines) {
        return new SmtpResponse(code, new ArrayList<>(lines));
    }

    public String encode() {
        if (lines.isEmpty()) {
            return code + " \r\n";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size() - 1; i++) {
            sb.append(code).append('-').append(lines.get(i)).append("\r\n");
        }
        sb.append(code).append(' ').append(lines.get(lines.size() - 1)).append("\r\n");
        return sb.toString();
    }
}
