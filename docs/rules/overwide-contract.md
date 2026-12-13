# overwide-contract

**Profile:** slop · **Category:** Overwide interfaces

A nullable parameter (`T?`) that no call in the whole program, tests included, passes `null`
or a nullable value to. The contract admits a case that never happens, and every `?.`, `?:`
and null check on the parameter inside the function is dead code.

Agents widen contracts "to be safe": they make a parameter nullable once, add handling for
`null`, and every caller then passes a non-null value.

```text
error[overwide-contract]: `name` of `greet` admits `null`, but no call passes it
 --> src/main/kotlin/demo/Greeting.kt:4:11
  |
4 | fun greet(name: String?): String = "hello, " + (name ?: "stranger")
  |           ^^^^^^^^^^^^^
   = evidence: 2 production calls and 1 test call pass a value whose type rules out `null`: …
   = evidence: `greet` is not overridable, not passed around as a value, and not public API of a published module
   = fix: change `name: String?` to `name: String` and delete the null handling of `name` in `greet`
```

An argument counts as nullable when its type admits null, including platform types from
Java (`String!`) and unbounded type parameters.

## When it stays silent

Variants in [`tests/fixtures/overwide-contract/variants/`](../../tests/fixtures/overwide-contract/variants/):

- any call passes `null` or a nullable value, tests included;
- a call leaves out a parameter whose default may be `null`;
- the function is passed around as a value (`::greet`), or used in any way other than a call;
- the function is open, abstract, an override, overridden, an interface member, `expect`/`actual`/`external`, an operator or `main`;
- the function has a framework annotation, its name appears in Java sources, or it is public API of a published module;
- only tests call it (that is `unwired-code`'s finding).

## Fix

Make the parameter non-nullable and delete the handling of `null`.
