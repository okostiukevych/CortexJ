package io.cortexj.a2a;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A2A {@code AgentCard} descriptor published at {@code /.well-known/agent.json} (#268).
 */
public final class AgentCard {

    private final String name;
    private final String description;
    private final String url;
    private final String version;
    private final boolean streaming;
    private final List<String> skills;

    public AgentCard(String name,
                     String description,
                     String url,
                     String version,
                     boolean streaming,
                     List<String> skills) {
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalArgumentException("AgentCard name must not be blank");
        }
        this.name = name.trim();
        this.description = description == null ? "" : description;
        this.url = url == null ? "" : url.trim();
        this.version = (version == null || version.trim().isEmpty()) ? io.cortexj.protocol.internal.Rpc.implementationVersion() : version.trim();
        this.streaming = streaming;
        this.skills = skills == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(skills));
    }

    public String name() {
        return name;
    }

    public String description() {
        return description;
    }

    public String url() {
        return url;
    }

    public String version() {
        return version;
    }

    public boolean streaming() {
        return streaming;
    }

    public List<String> skills() {
        return List.copyOf(skills);
    }
}
