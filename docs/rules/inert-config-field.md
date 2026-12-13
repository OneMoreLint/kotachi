# inert-config-field

**Profile:** experimental · **Category:** Dead & hollow layers

On the corpus 3 of 3 labeled findings are true (95% Wilson [0.44, 1.00]). The `slop` profile needs at
least 30.

A setting users can give that changes nothing: a field of a configuration class, or an option of
a command-line command, that production code loads and never reads. Agents add `timeoutSeconds`
or `--verbose` with the rest of a feature and never wire it in; users then set it and see nothing
happen.

```text
error[inert-config-field]: option `Serve.verbose` is parsed but never read
  --> src/main/kotlin/demo/Main.kt:14:17
   |
14 |     private val verbose by option().flag()
   |                 ^^^^^^^
   = evidence: `Serve` is a Clikt command, and production code reaches it
   = evidence: nothing reads `verbose`, in production or tests
   = fix: delete `verbose` (and its key in config files and docs), or read it where the option should take effect
```

Configuration classes are:

- classes annotated with Spring Boot's `@ConfigurationProperties`;
- Clikt commands (subclasses of `CliktCommand`, `CoreCliktCommand` and the like), whose
  settings are the properties delegated to `option(...)` and `argument(...)`;
- classes named `*Config`, `*Configuration`, `*Settings`, `*Options`, `*Properties`,
  `*Preferences` or `*Prefs`, whose settings are their stored properties.
- Kora configuration interfaces (`@ConfigSource`, `@ConfigValueExtractor`, and Kora 2's
  `@ConfigSource` and `@ConfigMapper`) and the interfaces their settings return, whose settings
  are their zero-argument functions and properties, with a default or not. Kora generates the
  implementation, so a read through it counts and its own code does not.

A read is any use from code that is not generated, except an assignment and a named argument
that passes a value in (`ServerConfig(timeoutSeconds = 10)`). A field only tests read is reported,
and the finding lists those reads.

## When it stays silent

Variants in [`tests/fixtures/inert-config-field/variants/`](../../tests/fixtures/inert-config-field/variants/):

- production code reads the field;
- production code never reaches the class (that is `unwired-code`'s finding);
- the field is computed (a custom getter, a delegate), an override, or skipped by serializers
  (`@Transient`, `@JsonIgnore`);
- its name or getter appears in Java sources;
- the class is handed to an `external` (JNI) function, directly or as a property of one: native code reads it;
- the class is not named or annotated as configuration, or is public API of a published module.

## Fix

Delete the setting and its key in configuration files and docs, or read it where it should take effect.
