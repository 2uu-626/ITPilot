package com.itpilot.model;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import okhttp3.Call;
import okhttp3.Interceptor;
import okhttp3.Response;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Component;

@Component
public class ModelCancellation {
    private static final String HEADER = "X-ITPilot-Stream";
    private final Map<String, Stream> streams = new ConcurrentHashMap<>();

    public Stream open() {
        String id = UUID.randomUUID().toString();
        var stream = new Stream(id);
        streams.put(id, stream);
        return stream;
    }

    Response intercept(Interceptor.Chain chain) throws IOException {
        String id = chain.request().header(HEADER);
        if (id == null) return chain.proceed(chain.request());
        Stream stream = streams.get(id);
        if (stream == null) throw new IOException("Stopped ITPilot stream");
        stream.register(chain.call());
        return chain.proceed(chain.request().newBuilder().removeHeader(HEADER).build());
    }

    public final class Stream implements AutoCloseable {
        private final String id;
        private final Set<Call> calls = ConcurrentHashMap.newKeySet();
        private volatile boolean stopped;

        private Stream(String id) {
            this.id = id;
        }

        public OpenAiChatOptions.Builder options() {
            return OpenAiChatOptions.builder().customHeaders(Map.of(HEADER, id));
        }

        private void register(Call call) throws IOException {
            calls.add(call);
            if (stopped) {
                call.cancel();
                throw new IOException("Stopped ITPilot stream");
            }
        }

        public void cancel() {
            stopped = true;
            calls.forEach(Call::cancel);
        }

        @Override
        public void close() {
            cancel();
            streams.remove(id, this);
        }
    }
}
