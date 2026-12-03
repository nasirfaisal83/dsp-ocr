package dsp.ocr.local;

import dsp.ocr.common.Summary;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HtmlWriterTest {

    @Test
    void rendersImageWithLinkAndText() {
        String html = HtmlWriter.render(new Summary("j", List.of(
                new Summary.Entry("http://x.com/a.png", "Hello\nWorld", null))));
        assertTrue(html.contains("<title>OCR</title>"));
        assertTrue(html.contains("<a href=\"http://x.com/a.png\"><img src=\"http://x.com/a.png\"></a><br>"));
        assertTrue(html.contains("Hello<br>"));
        assertTrue(html.contains("World"));
    }

    @Test
    void rendersFailureAsLinkPlusShortDescription() {
        String html = HtmlWriter.render(new Summary("j", List.of(
                new Summary.Entry("http://x.com/missing.png", null, "HTTP 404 Not Found"))));
        assertTrue(html.contains("<a href=\"http://x.com/missing.png\">http://x.com/missing.png</a> HTTP 404 Not Found"));
        assertFalse(html.contains("<img"));
    }

    @Test
    void escapesOcrTextAndUrls() {
        String html = HtmlWriter.render(new Summary("j", List.of(
                new Summary.Entry("http://x.com/a.png?a=1&b=\"2\"", "<script>alert(1)</script> & co", null))));
        assertFalse(html.contains("<script>"));
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt; &amp; co"));
        assertTrue(html.contains("a=1&amp;b=&quot;2&quot;"));
    }

    @Test
    void emptyTextAndNonHttpUrls() {
        String html = HtmlWriter.render(new Summary("j", List.of(
                new Summary.Entry("http://x.com/blank.png", "  ", null),
                new Summary.Entry("javascript:alert(1)", null, "Invalid URL"))));
        assertTrue(html.contains("(no text found)"));
        assertFalse(html.contains("href=\"javascript"));
        assertTrue(html.contains("javascript:alert(1) Invalid URL"));
    }
}
