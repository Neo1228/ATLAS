package com.atlas.crash;

/**
 * 프로세스 즉사를 흉내 내는 신호. {@link Error}라서 production의 {@code catch (RuntimeException)}이 삼키지 못하고
 * transaction은 롤백된다. 스택 정보는 crash 지점 보고에 쓰지 않으므로 만들지 않는다.
 */
public final class SimulatedCrash extends Error {
    private static final long serialVersionUID = 1L;

    private final String point;

    public SimulatedCrash(String point) {
        super("simulated crash at " + point, null, false, false);
        this.point = point;
    }

    public String point() {
        return point;
    }
}
