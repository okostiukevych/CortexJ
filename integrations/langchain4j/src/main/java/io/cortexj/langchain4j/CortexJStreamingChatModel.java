package io.cortexj.langchain4j;

import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import io.cortexj.CortexJ;
import io.cortexj.error.CortexJException;
import io.cortexj.inference.GenerationRequest;
import io.cortexj.model.ModelHandle;
import io.cortexj.model.ModelReference;
import io.cortexj.stream.StreamCompletion;
import io.cortexj.stream.StreamSubscription;
import io.cortexj.stream.TokenConsumer;
import io.cortexj.stream.TokenStream;

public final class CortexJStreamingChatModel implements dev.langchain4j.model.chat.StreamingChatModel, AutoCloseable {

    private final CortexJ platform;
    private final ModelHandle handle;
    private final boolean ownsPlatform;

    public CortexJStreamingChatModel(String modelReference) {
        this(CortexJ.builder().build(), modelReference, true);
    }

    public CortexJStreamingChatModel(CortexJ platform, String modelReference) {
        this(platform, modelReference, false);
    }

    private CortexJStreamingChatModel(CortexJ platform, String modelReference, boolean ownsPlatform) {
        try {
            this.platform = platform;
            this.ownsPlatform = ownsPlatform;
            this.handle = platform.models().load(ModelReference.of(modelReference));
        } catch (Throwable t) {
            if (ownsPlatform && platform != null) {
                try {
                    platform.close();
                } catch (Throwable suppressed) {
                    t.addSuppressed(suppressed);
                }
            }
            throw t;
        }
    }

    @Override
    public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
        TokenStream stream = generator().stream(CortexJChatModel.toGenerationRequest(request));
        StringBuilder collected = new StringBuilder();
        try {
            stream.subscribe(new TokenConsumer() {
                @Override
                public void onToken(io.cortexj.stream.Token token) {
                    synchronized (collected) {
                        collected.append(token.text());
                    }
                    handler.onPartialResponse(token.text());
                }

                @Override
                public void onComplete(StreamCompletion completion) {
                    String text;
                    synchronized (collected) {
                        text = collected.toString();
                    }
                    ChatResponse.Builder builder = ChatResponse.builder()
                            .aiMessage(dev.langchain4j.data.message.AiMessage.from(text));
                    if (completion != null) {
                        dev.langchain4j.model.chat.response.ChatResponseMetadata.Builder meta =
                                dev.langchain4j.model.chat.response.ChatResponseMetadata.builder();
                        boolean hasMeta = false;
                        if (completion.usage() != null && completion.usage().isKnown()) {
                            meta.tokenUsage(new dev.langchain4j.model.output.TokenUsage(
                                    (int) completion.usage().inputTokens(),
                                    (int) completion.usage().outputTokens()));
                            hasMeta = true;
                        }
                        dev.langchain4j.model.output.FinishReason fr =
                                CortexJChatModel.finishReason(completion.finishReason());
                        if (fr != null) {
                            meta.finishReason(fr);
                            hasMeta = true;
                        }
                        if (hasMeta) {
                            builder.metadata(meta.build());
                        }
                    }
                    ChatResponse response = builder.build();
                    try {
                        stream.close();
                    } finally {
                        handler.onCompleteResponse(response);
                    }
                }

                @Override
                public void onError(CortexJException error) {
                    try {
                        stream.close();
                    } finally {
                        handler.onError(error);
                    }
                }
            });
        } catch (Throwable failure) {
            try {
                stream.close();
            } catch (Throwable suppressed) {
                failure.addSuppressed(suppressed);
            }
            throw failure;
        }
    }

    @Override
    public void close() {
        handle.close();
        if (ownsPlatform) {
            platform.close();
        }
    }

    io.cortexj.inference.TextGenerationCapability generator() {
        return handle.capability(io.cortexj.inference.TextGenerationCapability.class);
    }
}
