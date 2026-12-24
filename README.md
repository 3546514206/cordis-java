# cordis-java

[Cordis](https://github.com/cordisjs/cordis) 的 Java 移植。Cordis 是一个以「时空可组合性」为核心的元框架：插件之间通过 `Context` 的服务注入、事件与生命周期钩子组合，而不是直接互相引用。本项目按包逐一对照 TypeScript 源码移植，测试也逐一移植自上游的 `*.spec.ts`，目标是行为一致，而不是重新设计一套 Java 风格的框架。

- 上游版本：`@cordisjs/core` 4.0.0-rc.16
- Java 8+，Maven 构建
- 测试框架 JUnit 5

## 模块

| 模块 | 上游包 | 内容 |
| --- | --- | --- |
| `cordis-core` | `@cordisjs/core` | `Context`、`Fiber`、`Service`、`EventEmitter`、`Loop`、`Isolate` / `Intercept` 表、`Schema` 接口 |
| `cordis-logger` | `@cordisjs/logger` | `Logger` 服务、`Formatter`、`Exporter` 接口 |
| `cordis-logger-console` | `@cordisjs/logger-console` | 控制台输出，`Inspect` 对象展开 |
| `cordis-spec` | `@cordisjs/spec` | `Spec` 组合子、`Expression` 表达式求值 |
| `cordis-group` | `@cordisjs/group` | `Group` 组件：把一组配置批量挂载为子 fiber，`settle()` 聚合子项结果 |
| `cordis-timer` | `@cordisjs/timer` | `Timer` 服务（`setTimeout` / `setInterval` / `throttle` / `debounce`），`Scheduler` 抽象，`RealScheduler` 基于 `ScheduledExecutorService` |
| `cordis-include` | `@cordisjs/include` | 仅占位，尚未移植 |

依赖关系：`core` ← `logger` ← `logger-console`；`core` ← `spec` ← `group`；`core` ← `timer`。

## 构建与测试

```bash
mvn test
```

`run-tests.sh` 是不依赖 Maven 的另一条路：直接用 `javac` 把各模块编译到 `build/<module>/`，再用 JUnit Platform Launcher 跑测试。它的依赖解析只认已有的 `build/<module>/classes`，所以单独跑某个模块之前要先全量跑过一次：

```bash
./run-tests.sh                 # 全部，按依赖顺序编译
./run-tests.sh cordis-group    # 只重跑 group，依赖模块取自 build/ 下已编译的产物
```

## 与 TypeScript 版本的对应

移植时遵循几条固定规则，阅读源码时可以按这些规则在两边之间对照：

- 每个上游 `.ts` 文件对应一个同名 `.java`，类名、方法名、字段名保持不变，包括 TS 里的下划线前缀私有字段（`_runtime`、`_settle`）。
- `Promise` 对应 `CompletableFuture`，`await` 对应 `join()` / `thenCompose`。JS 单线程跑所有 promise 回调这一点由 `Loop` 承担：一个守护线程、一把锁，所有续体按先进先出排队，所以「微任务」的相对顺序与 TS 实现一致。测试结束时调用 `root.loop.shutdown()` 释放线程。
- `Disposable` / `AsyncDisposable` 是 `cordis.core` 包里的接口；`Fiber.effect()` 返回 `AsyncDisposable`，可以用 `settled()` 等待副作用的 setup 稳定。
- `Schema` 是一个函数式接口（`Object validate(Object value)`），校验失败抛 `Errors.ValidationError`，问题列表为 `Schema.Issue`。上游依赖的 schemastery 构建器没有移植，配置校验由各模块自行实现。

## 已知差异

- `cordis-include` 未移植。
- `cordis-timer` 的 `Timer` 以 `ScheduledExecutorService` 为后端，所有定时类方法返回 `AsyncDisposable`；测试通过注入 `FakeScheduler` 控制时间，不打真实的时间。
- `Logger` 的输出格式化由 `Formatter` 负责，与上游 `@cordisjs/logger` 的 `Formatter` 保持同一结构，但 `Inspect` 对 Java 对象（`Map`、`List`、数组、`toString`）的展开规则是按 Java 类型系统重新实现的，不保证与 `util.inspect` 逐字符一致。

## 许可

MIT + NO CLAUDE License（[MITNC-1.0](https://github.com/the-shop/mitnc)），见 [LICENSE](./LICENSE)。上游 Cordis 以 MIT 许可发布，其版权声明保留在 [NOTICE](./NOTICE)。
