package demo;

public final class Caller {
    private Caller() {}

    public static String call() {
        return GreetingKt.fromJava(null);
    }
}
