package com.zoffl.mybot.device;

final class HiddenDisplayPool<T> {
    interface Factory<T> { T create() throws Exception; }

    T target;
    String owner;
    long generation;
    long idleDeadline;

    T acquire(String nextOwner, Factory<T> factory) throws Exception {
        if (owner != null && !owner.equals(nextOwner)) throw new IllegalStateException("busy");
        if (target == null) target = factory.create();
        owner = nextOwner;
        generation++;
        idleDeadline = 0;
        return target;
    }

    T owned(String requestedOwner) {
        return owner != null && owner.equals(requestedOwner) ? target : null;
    }

    boolean release(String requestedOwner, long now) {
        if (owned(requestedOwner) == null) return false;
        owner = null;
        generation++;
        idleDeadline = now + 60_000;
        return true;
    }

    T expire(long expectedGeneration, long now) {
        if (owner != null || generation != expectedGeneration || idleDeadline == 0 || now < idleDeadline) return null;
        return destroy();
    }

    T destroy() {
        T previous = target;
        target = null;
        owner = null;
        idleDeadline = 0;
        generation++;
        return previous;
    }
}
