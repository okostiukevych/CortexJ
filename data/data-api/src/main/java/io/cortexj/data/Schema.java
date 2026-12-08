package io.cortexj.data;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class Schema {

    private final List<String> names;
    private final List<ColType> types;

    public Schema(List<String> names, List<ColType> types) {
        if (names == null || types == null || names.size() != types.size()) {
            throw new IllegalArgumentException("schema needs parallel names and types");
        }
        Set<String> seen = new HashSet<String>(names.size() * 2);
        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i);
            if (name == null) {
                throw new IllegalArgumentException("column name must not be null at index " + i);
            }
            if (!seen.add(name)) {
                throw new IllegalArgumentException("duplicate column name: " + name);
            }
            if (types.get(i) == null) {
                throw new IllegalArgumentException("column type must not be null for column: " + name);
            }
        }
        this.names = Collections.unmodifiableList(new ArrayList<String>(names));
        this.types = Collections.unmodifiableList(new ArrayList<ColType>(types));
    }

    public List<String> names() {
        return names;
    }

    public List<ColType> types() {
        return types;
    }

    public int size() {
        return names.size();
    }

    public int indexOf(String name) {
        int index = names.indexOf(name);
        if (index < 0) {
            throw new IllegalArgumentException("unknown column: " + name);
        }
        return index;
    }
}
