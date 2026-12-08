package io.cortexj.langchain4j;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import io.cortexj.CortexJ;
import io.cortexj.inference.FinishReason;
import io.cortexj.inference.GenerationRequest;
import io.cortexj.inference.GenerationResponse;
import io.cortexj.inference.TextGenerationCapability;
import io.cortexj.model.ModelHandle;
import io.cortexj.model.ModelReference;

public final class CortexJChatModel implements dev.langchain4j.model.chat.ChatModel, AutoCloseable {

    private final CortexJ platform;
    private final ModelHandle handle;
    private final boolean ownsPlatform;

    public CortexJChatModel(String modelReference) {
        this(CortexJ.builder().build(), modelReference, true);
    }

    public CortexJChatModel(CortexJ platform, String modelReference) {
        this(platform, modelReference, false);
    }

    private CortexJChatModel(CortexJ platform, String modelReference, boolean ownsPlatform) {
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
    public dev.langchain4j.model.chat.response.ChatResponse chat(ChatRequest request) {
        GenerationResponse response = generator().generate(toGenerationRequest(request));
        dev.langchain4j.model.output.TokenUsage usage = response.usage() != null
                && response.usage().isKnown()
                ? new dev.langchain4j.model.output.TokenUsage(
                        (int) response.usage().inputTokens(), (int) response.usage().outputTokens())
                : null;
        dev.langchain4j.model.chat.response.ChatResponse.Builder builder =
                dev.langchain4j.model.chat.response.ChatResponse.builder()
                        .aiMessage(dev.langchain4j.data.message.AiMessage.from(response.text()));
        dev.langchain4j.model.output.FinishReason fr = finishReason(response.finishReason());
        if (usage != null || fr != null) {
            dev.langchain4j.model.chat.response.ChatResponseMetadata.Builder meta =
                    dev.langchain4j.model.chat.response.ChatResponseMetadata.builder();
            if (usage != null) {
                meta.tokenUsage(usage);
            }
            if (fr != null) {
                meta.finishReason(fr);
            }
            builder.metadata(meta.build());
        }
        return builder.build();
    }

    public String modelName() {
        return handle.descriptor().canonicalId();
    }

    @Override
    public void close() {
        handle.close();
        if (ownsPlatform) {
            platform.close();
        }
    }

    TextGenerationCapability generator() {
        return handle.capability(TextGenerationCapability.class);
    }

    static GenerationRequest toGenerationRequest(ChatRequest request) {
        GenerationRequest.Builder builder = GenerationRequest.builder();
        String lastUser = null;
        for (ChatMessage message : request.messages()) {
            if (message instanceof dev.langchain4j.data.message.SystemMessage sys) {
                builder.message(io.cortexj.model.ChatMessage.system(sys.text()));
            } else if (message instanceof UserMessage user) {
                String text = extractUserText(user);
                builder.message(io.cortexj.model.ChatMessage.user(text));
                lastUser = text;
            } else if (message instanceof dev.langchain4j.data.message.AiMessage ai) {
                builder.message(io.cortexj.model.ChatMessage.assistant(ai.text() == null ? "" : ai.text()));
            } else if (message instanceof dev.langchain4j.data.message.ToolExecutionResultMessage tool) {
                builder.message(io.cortexj.model.ChatMessage.tool(tool.id(), tool.text()));
            }
        }
        if (lastUser != null && !lastUser.isEmpty()) {
            builder.prompt(lastUser);
        }
        if (request.parameters() != null) {
            var p = request.parameters();
            if (p.temperature() != null) {
                builder.temperature(p.temperature().floatValue());
            }
            if (p.maxOutputTokens() != null) {
                builder.maxTokens(p.maxOutputTokens());
            }
            if (p.topP() != null) {
                builder.topP(p.topP().floatValue());
            }
            if (p.topK() != null) {
                builder.topK(p.topK());
            }
            if (p.stopSequences() != null) {
                for (String stop : p.stopSequences()) {
                    if (stop != null && !stop.isEmpty()) {
                        builder.stopSequence(stop);
                    }
                }
            }
        }
        return builder.build();
    }

    private static String extractUserText(UserMessage user) {
        if (user.hasSingleText()) {
            return user.singleText();
        }
        StringBuilder sb = new StringBuilder();
        for (dev.langchain4j.data.message.Content content : user.contents()) {
            if (content instanceof dev.langchain4j.data.message.TextContent tc) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(tc.text());
            }
        }
        return sb.toString();
    }

    static String userText(ChatRequest request) {
        String last = null;
        for (ChatMessage message : request.messages()) {
            if (message instanceof UserMessage user) {
                last = extractUserText(user);
            }
        }
        return last == null ? "" : last;
    }

    static dev.langchain4j.model.output.FinishReason finishReason(FinishReason reason) {
        if (reason == null) {
            return null;
        }
        switch (reason) {
            case STOP:
                return dev.langchain4j.model.output.FinishReason.STOP;
            case LENGTH:
                return dev.langchain4j.model.output.FinishReason.LENGTH;
            case CONTENT_FILTER:
                return dev.langchain4j.model.output.FinishReason.CONTENT_FILTER;
            case TOOL_CALL:
                return dev.langchain4j.model.output.FinishReason.TOOL_EXECUTION;
            default:
                return dev.langchain4j.model.output.FinishReason.OTHER;
        }
    }
}
