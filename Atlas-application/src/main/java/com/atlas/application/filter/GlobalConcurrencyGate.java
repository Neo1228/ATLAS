package com.atlas.application.filter;

/** 여러 application instance가 공유하는 priority별 동시성 예산이다. */
public interface GlobalConcurrencyGate {
    Permit tryAcquire(RequestPriority priority);

    void release(RequestPriority priority, String token);

    record Permit(Status status, String token) {
        public static Permit notApplicable() {
            return new Permit(Status.NOT_APPLICABLE, null);
        }

        public static Permit admitted(String token) {
            return new Permit(Status.ADMITTED, token);
        }

        public static Permit rejected() {
            return new Permit(Status.REJECTED, null);
        }

        public static Permit unavailable() {
            return new Permit(Status.UNAVAILABLE, null);
        }
    }

    enum Status { ADMITTED, REJECTED, UNAVAILABLE, NOT_APPLICABLE }
}
