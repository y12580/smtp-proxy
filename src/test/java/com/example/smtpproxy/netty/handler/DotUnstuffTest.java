package com.example.smtpproxy.netty.handler;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for RFC 5321 §4.5.2 dot-unstuffing logic in SmtpDataAccumulatorHandler.
 */
class DotUnstuffTest {

    private static String unstuff(String input) {
        return new String(SmtpDataAccumulatorHandler.dotUnstuff(input.getBytes()));
    }

    @Test
    void noDotsUnchanged() {
        String input = "Hello\r\nWorld\r\n";
        assertThat(unstuff(input)).isEqualTo(input);
    }

    @Test
    void singleDotLineNotTouched() {
        // A line with a single '.' is the DATA terminator — the accumulator strips
        // \r\n.\r\n before calling dotUnstuff, so this case never reaches unstuff.
        // But if it did, a lone '.' line should not be modified (no double-dot).
        String input = "line1\r\n.\r\nline2\r\n";
        assertThat(unstuff(input)).isEqualTo(input);
    }

    @Test
    void doubleDotAtLineStartIsUnstuffed() {
        // Client sent "..foo" meaning the original line was ".foo"
        String input = "..foo\r\nbar\r\n";
        assertThat(unstuff(input)).isEqualTo(".foo\r\nbar\r\n");
    }

    @Test
    void doubleDotInMiddleOfLineNotTouched() {
        // ".." in the middle of a line is not dot-stuffing, must be preserved
        String input = "foo..bar\r\n";
        assertThat(unstuff(input)).isEqualTo("foo..bar\r\n");
    }

    @Test
    void multipleDotStuffedLines() {
        String input = "..line1\r\nnormal\r\n..line2\r\n";
        assertThat(unstuff(input)).isEqualTo(".line1\r\nnormal\r\n.line2\r\n");
    }

    @Test
    void dotStuffedFirstLine() {
        // First line of message (i==0) starting with ".."
        String input = "..firstline\r\nnormal\r\n";
        assertThat(unstuff(input)).isEqualTo(".firstline\r\nnormal\r\n");
    }

    @Test
    void tripleDotReducedToDouble() {
        // "..." at line start: client stuffed ".." → "...", unstuff removes one → ".."
        String input = "...foo\r\n";
        assertThat(unstuff(input)).isEqualTo("..foo\r\n");
    }

    @Test
    void emptyInputReturnsEmpty() {
        assertThat(unstuff("")).isEqualTo("");
    }

    @Test
    void fastPathNoDotLines() {
        // No line starts with ".." — fast path returns same array reference
        byte[] input = "hello\r\nworld\r\n".getBytes();
        byte[] result = SmtpDataAccumulatorHandler.dotUnstuff(input);
        assertThat(result).isSameAs(input);
    }

    @Test
    void mixedContentPreserved() {
        // Realistic email body: some stuffed, some not
        String input = "Subject line\r\n"
            + "..signature line starting with dot\r\n"
            + "normal line\r\n"
            + "another normal line with .. in middle\r\n"
            + "..another stuffed\r\n";
        String expected = "Subject line\r\n"
            + ".signature line starting with dot\r\n"
            + "normal line\r\n"
            + "another normal line with .. in middle\r\n"
            + ".another stuffed\r\n";
        assertThat(unstuff(input)).isEqualTo(expected);
    }
}
