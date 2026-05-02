package demo;

import java.lang.reflect.Method;

class MethodInvokerSupport {
    protected final Object target;
    protected final Method method;

    MethodInvokerSupport(Object target, Method method) {
        this.target = target;
        this.method = method;
    }

    protected void invoke() {
        try {
            this.method.setAccessible(true);
            this.method.invoke(this.target);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}

public class MethodInvokingRunnable extends MethodInvokerSupport implements Runnable {
    public MethodInvokingRunnable(Object target, Method method) {
        super(target, method);
    }

    @Override
    public void run() {
        invoke();
    }
}
