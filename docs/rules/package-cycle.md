# package-cycle

**Profile:** architecture · **Severity:** warning · **Category:** Architecture

Packages within one source set that depend on each other's declarations in a cycle. Reports one finding per strongly connected component at the first closing reference, with up to 6 edges as evidence.

```text
warning[package-cycle]: packages `demo.billing`, `demo.orders` depend on each other in a cycle
 --> src/main/kotlin/demo/billing/Invoice.kt:8:34
  |
8 | class Invoice(private val order: Order) {
  |                                  ^^^^^
   = evidence: `demo.billing` -> `demo.orders`: `demo.orders.Order` used at src/main/kotlin/demo/billing/Invoice.kt:8:34
   = evidence: `demo.orders` -> `demo.billing`: `demo.billing.taxRate` used at src/main/kotlin/demo/orders/Order.kt:7:43
   = fix: move what both packages need into a package they both depend on, or merge the packages
   = legit if: the packages are one component split across subpackages on purpose; then add `// kotachi-ignore[package-cycle]: <why>` above line 8 of `src/main/kotlin/demo/billing/Invoice.kt`
```

## Fix

Extract the shared types into a common package both depend on, or merge the cyclic packages.

## When it stays silent

Fixture: [`tests/fixtures/package-cycle/`](../../tests/fixtures/package-cycle/).

- Unused imports do not create an edge; only resolved declaration uses count.
- Test code and generated code are excluded.

## Suppression

```kotlin
// kotachi-ignore[package-cycle]: billing and orders form one cohesive domain package split by subpackage
class Invoice(private val order: Order)
```

Use `// kotachi-ignore-file[package-cycle]: <reason>` or `@Suppress("kotachi:package-cycle")` with a `// <reason>` comment.
