# write-only-state

**Profile:** experimental · **Severity:** error · **Category:** State · **Precision:** 1.00 (6/6, 95% CI [0.61, 1.00]; < 30 findings) · **Autofix:** yes

A mutable `var` property assigned in code and never read anywhere in the program, tests included.

```text
error[write-only-state]: `Tracker.lastEvent` is assigned but never read
 --> src/main/kotlin/demo/Tracker.kt:5:9
  |
5 |     var lastEvent: String? = null
  |         ^^^^^^^^^
   = evidence: 1 production assignment: src/main/kotlin/demo/Tracker.kt:11:9
   = evidence: no read, call or `::` reference to `Tracker.lastEvent` anywhere in the program, tests included
   = fix: delete `lastEvent` and its 1 assignment; if the value should matter, read it where it does
   = legit if: something kotachi cannot see reads it (reflection, a serializer, Java, a debugger); then say so with `// kotachi-ignore[write-only-state]: <who reads it>`
```

`x += 1`, `x++`, `x--` (when used as statements, including at the end of statement-only lambdas like `synchronized(lock) { hits++ }`), and named arguments (`Holder(x = 1)`) count as writes only. Using an increment's value (`"worker-${count++}"`) counts as a read. *Known limitation:* `x = x + 1` counts the RHS `x` as a read.

## Fix

Delete the property and its assignments, or read the stored value where intended.

**Autofix:** `kotachi fix` deletes the property and every assignment when both the initializer and each assigned value are pure (constants or names like `= 0`, `= Mode.IDLE`, `count++`) and every assignment is a standalone statement. Side-effecting assignments (`= System.nanoTime()`) are left for a person.

## When it stays silent

Guards are tested under [`tests/fixtures/write-only-state/variants/`](../../tests/fixtures/write-only-state/variants/):

- Any read, call, or `::` reference exists (tests included).
- Custom getter/setter, delegate (`by mutableStateOf`, `by Delegates.observable`), `override`, `open`, `abstract`, interface property, `const`, or `expect`/`actual`/`external`.
- Constructor property of a `data` class (`equals`/`hashCode`/`toString`/`componentN` read it).
- Framework-annotated property (`@Inject`, `@Value`, `[models.roots] binding_annotations`), reflective payload DTOs (`payload_param_annotations`), or property of a state-reading framework class (ORM entities, serializable DTOs). DI constructor-only class annotations (`instantiated_annotations`: `@Component`, `@Service`, `@Singleton`, Koin `@Single`/`@Factory`, etc.) and unreferenced project-local annotations do not suppress it.
- Read from compiled sibling bytecode (field access or getter, excluding setter-only calls), Java sources, native JNI, or public API of a published module.

## Suppression

```kotlin
// kotachi-ignore[write-only-state]: inspected via JMX / debugger dump
private var lastSyncAt: Long = 0L
```

Use `// kotachi-ignore-file[write-only-state]: <reason>` or `@Suppress("kotachi:write-only-state")` with a `// <reason>` comment.
