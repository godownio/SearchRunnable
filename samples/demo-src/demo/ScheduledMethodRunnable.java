package demo;

import java.lang.reflect.Method;

public class ScheduledMethodRunnable implements Runnable {
    private final Object target;
    private final Method method;

    public ScheduledMethodRunnable(Object target, Method method) {
        this.target = target;
        this.method = method;
    }

    @Override
    public void run() {
        try {
            this.method.setAccessible(true);
            this.method.invoke(this.target);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
