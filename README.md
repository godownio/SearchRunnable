# SearchHook

一个最小可用的 Java CLI 静态搜索工具，用来在 IDEA 项目目录中同时扫描业务源码和 `jar`，寻找 `Runnable#run()` 中带有危险行为的类。

当前规则重点覆盖：

- 反射调用，例如 `Method.invoke`
- 绕过可访问性限制，例如 `setAccessible`
- 动态类加载，例如 `Class.forName`
- 命令执行，例如 `Runtime.exec`、`ProcessBuilder.start`
- 本地库加载，例如 `System.load`

## 为什么能命中 `ScheduledMethodRunnable`

`org.springframework.scheduling.support.ScheduledMethodRunnable` 的 `run()` 会反射调用目标方法。当前版本会把它识别为：

- `run()` 方法命中 `reflection:Method.invoke`
- 类名本身带 `Runnable`

## 构建

```bash
mvn package
```

产物：

```text
target/searchhook-0.1.0-jar-with-dependencies.jar
```

## 使用

```bash
java -jar target/searchhook-0.1.0-jar-with-dependencies.jar <project-root>
```

示例输出：

```text
[severity=2] class=org.springframework.scheduling.support.ScheduledMethodRunnable source=jar-bytecode:runnable location=lib/spring-context-6.x.jar!/org/springframework/scheduling/support/ScheduledMethodRunnable.class hits=reflection:Method.invoke
```

## 当前边界

- 第一版对源码侧使用语法树和启发式规则，不做完整类型推导
- 第一版对 `jar` 侧使用 ASM 扫描字节码，优先分析 `run()V`
- 结果偏向“可疑候选”，适合做静态搜索入口，不等价于最终漏洞判定
