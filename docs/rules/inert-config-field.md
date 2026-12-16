# inert-config-field

**Profile:** experimental · **Severity:** error · **Category:** Dead & hollow layers · **Precision:** 1.00 (3/3, 95% CI [0.44, 1.00]; < 30 findings)

A field of a configuration class or a Clikt CLI option/argument that production loads but never reads — users can configure it and nothing changes.

```text
error[inert-config-field]: option `Serve.verbose` is parsed but never read
  --> src/main/kotlin/demo/Main.kt:14:17
   |
14 |     private val verbose by option().flag()
   |                 ^^^^^^^
   = evidence: `Serve` is a Clikt command, and production code reaches it
   = evidence: nothing reads `verbose`, in production or tests
   = fix: delete `verbose` (and its key in config files and docs), or read it where the option should take effect
   = legit if: something kotachi cannot see reads it (reflection, a template, Java, another build); then say so with `// kotachi-ignore[inert-config-field]: <who reads it>`
```

Recognized config types:
- Spring Boot `@ConfigurationProperties` classes.
- Clikt commands (`CliktCommand`, `CoreCliktCommand`, etc.) for properties delegated to `option(...)` / `argument(...)`.
- Classes named `*Config`, `*Configuration`, `*Settings`, `*Options`, `*Properties`, `*Preferences`, or `*Prefs`.
- Kora config interfaces (`@ConfigSource`, `@ConfigValueExtractor`, `@ConfigMapper`, and nested config interfaces) for zero-arg functions and properties.

Assignments and named arguments (`ServerConfig(timeoutSeconds = 10)`) are writes, not reads. Fields read only by tests are still reported (listing those test reads).

## Fix

Delete the setting (and its config keys/docs), or wire it in where it should take effect.

## When it stays silent

Guards are tested under [`tests/fixtures/inert-config-field/variants/`](../../tests/fixtures/inert-config-field/variants/):

- Any non-generated production code reads the field.
- Production never reaches the config class (reported by [`unwired-code`](unwired-code.md) instead).
- Computed/delegated property, `override`, or serializer-skipped (`@Transient`, `@JsonIgnore`).
- Field name or getter appears in Java sources, or the class is passed to an `external` (JNI) function.
- Public API of a published module, or class is not recognized as configuration.

## Suppression

```kotlin
// kotachi-ignore[inert-config-field]: read reflectively by Thymeleaf templates
val siteTitle: String = "Docs"
```

Use `// kotachi-ignore-file[inert-config-field]: <reason>` or `@Suppress("kotachi:inert-config-field")` with a `// <reason>` comment.
