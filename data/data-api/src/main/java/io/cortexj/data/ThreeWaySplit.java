package io.cortexj.data;

/**
 * Immutable three-way split of a dataset into train, validation, and test partitions (#231).
 */
public final class ThreeWaySplit<T> {

    private final T train;
    private final T validation;
    private final T test;

    public ThreeWaySplit(T train, T validation, T test) {
        this.train = train;
        this.validation = validation;
        this.test = test;
    }

    public T train() {
        return train;
    }

    public T validation() {
        return validation;
    }

    public T test() {
        return test;
    }
}
