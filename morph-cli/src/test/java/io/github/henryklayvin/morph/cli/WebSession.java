package io.github.henryklayvin.morph.cli;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Talks to a running {@code morph web} the way the browser does; by default it starts one in the test JVM. */
final class WebSession implements AutoCloseable {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern LINK = Pattern.compile("(http://127\\.0\\.0\\.1:\\d+/)#code=(\\S+)");

    private final HttpClient http = HttpClient.newHttpClient();
    private final CompletableFuture<Integer> exit;
    private final Supplier<String> output;
    private final URI base;
    private final String token;

    WebSession() throws Exception {
        this(new ByteArrayOutputStream());
    }

    private WebSession(ByteArrayOutputStream out) throws Exception {
        this(() -> out.toString(StandardCharsets.UTF_8), CompletableFuture.supplyAsync(() -> Main.run(
                new Terminal(out, out, StandardCharsets.UTF_8, false), "web", "--no-browser"),
                task -> Thread.ofPlatform().daemon().start(task)));
    }

    /**
     * @param output everything the command has printed so far
     * @param exit   completes with the exit code of the command
     */
    WebSession(Supplier<String> output, CompletableFuture<Integer> exit) throws Exception {
        this.output = output;
        this.exit = exit;
        Matcher link = LINK.matcher("");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!link.reset(output.get()).find()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("morph web did not start: " + output.get());
            }
            TimeUnit.MILLISECONDS.sleep(20);
        }
        base = URI.create(link.group(1));
        token = json(http.send(HttpRequest.newBuilder(base.resolve("/api/v1/session"))
                .header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(JSON.writeValueAsString(Map.of("code", link.group(2))))).build(),
                BodyHandlers.ofString())).get("token").asString();
    }

    String output() {
        return output.get();
    }

    JsonNode upload(String name, byte[] content) throws Exception {
        return json(http.send(request("/api/v1/files").header("Content-Type", "application/octet-stream")
                .header("X-Morph-Filename", URLEncoder.encode(name, StandardCharsets.UTF_8))
                .POST(BodyPublishers.ofByteArray(content)).build(), BodyHandlers.ofString()));
    }

    /** Uploads, converts and downloads every result. */
    List<byte[]> convert(String name, byte[] content, String target, Map<String, String> options) throws Exception {
        JsonNode file = upload(name, content);
        JsonNode job = json(http.send(request("/api/v1/jobs").header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(JSON.writeValueAsString(Map.of("inputs",
                        List.of(file.get("id").asString()), "target", target, "options", options)))).build(),
                BodyHandlers.ofString()));
        String id = job.get("id").asString();
        while (List.of("QUEUED", "RUNNING").contains(job.get("state").asString())) {
            TimeUnit.MILLISECONDS.sleep(10);
            job = json(http.send(request("/api/v1/jobs/" + id).build(), BodyHandlers.ofString()));
        }
        if (!job.get("state").asString().equals("SUCCEEDED")) {
            throw new AssertionError(job.toString());
        }
        List<byte[]> outputs = new ArrayList<>();
        for (int i = 0; i < job.get("result").get("outputs").size(); i++) {
            outputs.add(http.send(request("/api/v1/jobs/" + id + "/outputs/" + i).build(),
                    BodyHandlers.ofByteArray()).body());
        }
        return outputs;
    }

    /** Asks the service to stop and returns the exit code of the command. */
    int shutdown() throws Exception {
        http.send(request("/api/v1/shutdown").POST(BodyPublishers.noBody()).build(), BodyHandlers.discarding());
        return exit.get(20, TimeUnit.SECONDS);
    }

    @Override
    public void close() throws Exception {
        if (!exit.isDone()) {
            shutdown();
        }
        http.close();
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(base.resolve(path)).header("Authorization", "Bearer " + token);
    }

    private static JsonNode json(HttpResponse<String> response) {
        if (response.statusCode() >= 300) {
            throw new AssertionError(response.statusCode() + " " + response.body());
        }
        return JSON.readTree(response.body());
    }
}
