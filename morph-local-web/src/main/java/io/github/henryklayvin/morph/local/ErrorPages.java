package io.github.henryklayvin.morph.local;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.handler.ErrorHandler;
import org.eclipse.jetty.util.Callback;

/**
 * Answers for requests that Jetty refuses before Morph sees them: ambiguous paths, oversized headers, a missing
 * Host. Jetty's own pages are HTML without the security headers; these are plain text with the same headers as every
 * other response, and they never repeat anything from the request.
 */
final class ErrorPages extends ErrorHandler {

    @Override
    protected void generateResponse(Request request, Response response, int code, String message, Throwable cause,
            Callback callback) {
        prepare(response.getHeaders());
        response.write(true, body(code), callback);
    }

    private static void prepare(HttpFields.Mutable headers) {
        RequestGuard.SECURITY_HEADERS.forEach(headers::put);
        headers.put(HttpHeader.CONTENT_TYPE, "text/plain; charset=utf-8");
    }

    private static ByteBuffer body(int status) {
        return ByteBuffer.wrap("Requisição não aceita (HTTP %d).%n".formatted(status).getBytes(StandardCharsets.UTF_8));
    }
}
