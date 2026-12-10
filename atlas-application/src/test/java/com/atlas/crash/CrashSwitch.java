package com.atlas.crash;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * durable 경계(DB commit, 외부 호출)를 세고, 지정한 경계의 앞이나 뒤에서 {@link SimulatedCrash}를 던진다.
 *
 * <p>대상 스레드(시나리오를 재생하는 테스트 스레드) 하나만 센다. crash가 일어난 뒤에는 그 스레드가 죽은 프로세스로
 * 취급되어 모든 경계 앞에서 같은 신호가 다시 던져진다. 그래서 production 코드의 {@code finally} 블록이 실제로는
 * 실행되지 않았을 쓰기를 남기지 못한다. {@link #restart()}가 재시작을 흉내 낸다.
 */
public final class CrashSwitch {
    public enum Side { BEFORE, AFTER }

    /** crash 지점. {@code ordinal}은 1부터 세는 경계 번호다. */
    public record Point(int ordinal, Side side) {
        @Override
        public String toString() {
            return ordinal + "/" + side;
        }
    }

    /** 골든 실행이 기록한 경계. */
    public record Boundary(int ordinal, String kind, String label) { }

    private Thread owner;
    private int counter;
    private Point armed;
    private boolean dead;
    private String firedLabel;
    private int externalCalls;
    private int fires;
    private final List<Boundary> trace = new ArrayList<>();

    /** 현재 스레드를 대상으로 센다. {@code point}가 null이면 crash 없이 경계만 기록한다(골든 실행). */
    public synchronized void begin(Point point) {
        owner = Thread.currentThread();
        counter = 0;
        armed = point;
        dead = false;
        firedLabel = null;
        externalCalls = 0;
        fires = 0;
        trace.clear();
    }

    /** 세기를 끝내고 기록한 경계를 돌려준다. */
    public synchronized List<Boundary> end() {
        owner = null;
        armed = null;
        dead = false;
        return List.copyOf(trace);
    }

    public synchronized boolean fired() {
        return firedLabel != null;
    }

    public synchronized String firedLabel() {
        return firedLabel;
    }

    /** 재시작: 죽은 상태를 풀고 더는 죽이지 않는다. 경계 기록과 세기는 {@link #end()}까지 이어 간다. */
    public synchronized void restart() {
        armed = null;
        dead = false;
    }

    /** 지금까지 crash 신호를 던진 횟수. 한 바퀴 안에서 crash가 있었는지 판정하는 데 쓴다. */
    public synchronized int fires() {
        return fires;
    }

    /** 지금까지 센 외부 호출(PayPal, location) 수. worker 한 바퀴가 놀았는지 판정하는 데 쓴다. */
    public synchronized int externalCalls() {
        return externalCalls;
    }

    /** 경계 시작. 대상 스레드가 아니면 -1. 앞 crash 지점이면 여기서 던진다. */
    public int enter(String kind, Supplier<String> label) {
        synchronized (this) {
            if (owner != Thread.currentThread()) return -1;
            if (dead) throw new SimulatedCrash("dead process: " + firedLabel);
            int ordinal = ++counter;
            if (kind.equals("EXTERNAL")) externalCalls++;
            if (armed == null) {
                trace.add(new Boundary(ordinal, kind, label.get()));
            } else if (armed.ordinal() == ordinal && armed.side() == Side.BEFORE) {
                fire(kind + " " + label.get());
            }
            return ordinal;
        }
    }

    /** 경계 완료. 뒤 crash 지점이면 여기서 던진다. */
    public void exit(int ordinal, String kind, Supplier<String> label) {
        if (ordinal < 0) return;
        synchronized (this) {
            if (owner != Thread.currentThread()) return;
            if (armed != null && armed.ordinal() == ordinal && armed.side() == Side.AFTER) {
                fire(kind + " " + label.get());
            }
        }
    }

    private void fire(String label) {
        dead = true;
        fires++;
        firedLabel = label;
        throw new SimulatedCrash(armed + " " + label);
    }
}
