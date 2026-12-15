# write-only-state

**Profile:** experimental · **Category:** State

On the corpus 6 of 6 labeled findings are true (95% Wilson [0.61, 1.00]). The `slop` profile needs at
least 30.

A `var` the program assigns and never reads, tests included. Every assignment is dead work, and
the property suggests state that something depends on when nothing does. Agents add such fields
"for later": a `lastSyncTime` set after each sync, a `retryCount` incremented and never checked.

```text
error[write-only-state]: `Tracker.lastEvent` is assigned but never read
 --> src/main/kotlin/demo/Tracker.kt:5:9
  |
5 |     var lastEvent: String? = null
  |         ^^^^^^^^^
   = evidence: 1 production assignment: src/main/kotlin/demo/Tracker.kt:11:9
   = evidence: no read, call or `::` reference to `Tracker.lastEvent` anywhere in the program, tests included
   = fix: delete `lastEvent` and its 1 assignment; if the value should matter, read it where it does
```

`x += 1`, `x++` and `x--` count as assignments only: their implicit read feeds the assignment.
An increment whose result is used (`"worker-${count++}"`) is a read. One that ends a lambda is the
lambda's result, which is used only if the call's result is: `synchronized(lock) { hits++ }` and
`key?.let { misses++ }` as statements assign and read nothing. A named argument
(`Holder(x = 1)`) passes a value in and is not a read either.

## When it stays silent

Variants in [`tests/fixtures/write-only-state/variants/`](../../tests/fixtures/write-only-state/variants/):

- any code reads it, tests included;
- it has a custom setter or getter, or a delegate (`by Delegates.observable`, `by mutableStateOf`);
- it is an override, open or abstract (an interface property included: its implementation stores and reads it), `const`, or `expect`/`actual`/`external`;
- it is a constructor property of a data class (`equals`, `hashCode`, `toString` and `componentN` read it);
- it has a framework annotation (`@Inject`, `@Value`), or its class has one that reads fields (ORM entities, serializable DTOs). A dependency injector's class annotation (`@Component`, `@Service`, `@Singleton`, Kora's `@Component`/`@Root`, Koin's `@Single`/`@Factory`, `@HiltViewModel`) does not count: the injector constructs the class and reads none of its state. Nor does an annotation the project declares that nothing reads;
- its name or getter appears in Java sources, or it is public API of a published module.

`x = x + 1` reads `x` in a separate expression, so syntactic write detection counts it as a read (a known
limitation compared with `x += 1`).

## Fix

Delete the property and its assignments, or read it where the value was meant to matter.

`kotachi fix` deletes them when that deletes nothing that runs: the initializer and every assigned value are
constants or names (`= 0`, `= Mode.IDLE`, `this.count += 1`, `count++`), and each assignment is a statement
of its own, not the result of a lambda. An assignment of a call's result (`= System.nanoTime()`) stays for a
person to judge.
