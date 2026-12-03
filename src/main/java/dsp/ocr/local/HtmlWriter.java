package dsp.ocr.local;

import dsp.ocr.common.Summary;

/**
 * Renders the summary as the output HTML (same structure as the sample output file):
 * each image (linking to the original) followed by its text, or - when the image could not be
 * processed - a link to the input URL followed by a short description of the problem.
 */
public final class HtmlWriter {
    private HtmlWriter() {}

    public static String render(Summary summary) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("<html><head><meta http-equiv=\"Content-Type\" content=\"text/html; charset=UTF-8\"><title>OCR</title>\n")
          .append("</head><body>\n");
        for (Summary.Entry e : summary.entries()) {
            String url = escape(e.url());
            boolean linkable = isHttpUrl(e.url());
            sb.append("\t<p>\n\t\t");
            if (e.failed()) {
                sb.append(linkable ? "<a href=\"" + url + "\">" + url + "</a>" : url)
                  .append(' ').append(escape(e.error())).append('\n');
            } else {
                if (linkable) sb.append("<a href=\"").append(url).append("\"><img src=\"").append(url).append("\"></a><br>\n");
                else sb.append(url).append("<br>\n");
                String text = e.text() == null ? "" : e.text().strip();
                sb.append("\t\t").append(text.isEmpty() ? "<i>(no text found)</i>" : escape(text).replace("\n", "<br>\n\t\t")).append('\n');
            }
            sb.append("\t</p>\n");
        }
        sb.append("</body></html>\n");
        return sb.toString();
    }

    /** Only http(s) URLs become links/images (an input line like "javascript:..." is shown as text). */
    static boolean isHttpUrl(String s) {
        String lower = s.toLowerCase();
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    static String escape(String s) {
        StringBuilder out = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                case '\r' -> { }
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}
