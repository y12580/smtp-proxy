package com.example.smtpproxy.session;

import lombok.Data;

@Data
public class SmtpCommand {
    private final String verb;
    private final String argument;

    public static SmtpCommand parse(String line) {
        if (line == null || line.isBlank()) {
            return new SmtpCommand("", "");
        }
        int spaceIdx = line.indexOf(' ');
        if (spaceIdx < 0) {
            return new SmtpCommand(line.trim().toUpperCase(), "");
        }
        return new SmtpCommand(
            line.substring(0, spaceIdx).trim().toUpperCase(),
            line.substring(spaceIdx + 1).trim()
        );
    }

    public boolean is(String verb) {
        return this.verb.equalsIgnoreCase(verb);
    }
}
