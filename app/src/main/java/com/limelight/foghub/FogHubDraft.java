package com.limelight.foghub;

import java.util.Objects;

/** An editable field and the last value read from FogHub. */
final class FogHubDraft<T> {
    T saved, value;
    boolean conflict;

    FogHubDraft(T initial) {
        saved = value = initial;
    }

    void edit(T next) {
        value = next;
        if (!dirty()) conflict = false;
    }

    boolean dirty() {
        return !Objects.equals(saved, value);
    }

    boolean conflictsWith(T current, T desired) {
        return !Objects.equals(saved, current) && !Objects.equals(desired, current);
    }

    void refresh(T current) {
        if (Objects.equals(saved, current)) return;
        if (!dirty()) value = current;
        conflict = !Objects.equals(value, current);
        saved = current;
    }
}
