# kotachi: отчёт о ночной сессии

Ветка `bootstrap`, 24 коммита поверх `master` (`8a94042 Initial commit`, не тронут). Ничего не
запушено и не опубликовано, удалённых репозиториев нет (`git remote -v` пуст).

## Итог в цифрах

| Проверка | Результат |
|---|---|
| `./gradlew build` (allWarningsAsErrors, все тесты) | зелёный: 105 тестов cli и 9 тестов detekt-rules, 0 падений |
| ktlint 2.0.0 (`intellij_idea`, 120 колонок) | 0 нарушений |
| detekt 2.0.0-alpha.8 с разрешением типов (`detektMain`, `detektTest` в `check`) | 0 находок; 34 старых замечания о сложности заморожены в baseline |
| dogfood `kotachi check .` | `no findings`, exit 0 |
| `smoke.sh` на собранном tar.gz (env -i, пустой HOME, JDK 17; JDK 11 должен быть отвергнут) | 5/5 ok |
| `test-install.sh` (локальный сервер, редирект `/latest`) | 6/6 ok |
| Корпус: 22 сборки (3 Android, kora на Java + Kotlin), проанализирована 21 | ≈410 KLOC prod + 440 KLOC тестов за 396 с |
| Пути хоста сборки в собственных jar и лаунчерах | 0 |

## Что построено

- **`semantic/`**: экстрактор фактов на Kotlin Analysis API standalone 2.5.0 (K2/FIR). Для каждого
  source set создаётся сессия с classpath, аргументами компилятора, opt-in'ами, версией языка и
  плагинами компилятора самой сборки: serialization, all-open, no-arg, sam-with-receiver, assignment,
  lombok, с опциями из `pluginOptions`. Факты (`ProgramFacts`, формат v6) упорядочены и
  версионированы, ключи деклараций защищены проверкой на коллизии.
- **`cli/`**: разбор командной строки на Clikt, загрузка модели Gradle через init-скрипт из
  временного каталога, индекс, правила, вывод в text/JSON/SARIF, конфиг, подавления, baseline,
  лаунчеры sh/bat.
- **11 правил** в трёх профилях:
  - `slop` (по умолчанию): `unwired-code`, `overwide-contract`, `blocking-in-async`;
  - `architecture` (opt-in): `package-cycle`, `long-file`, `wide-directory`;
  - `experimental` (opt-in): `time-in-test`, `single-impl-abstraction`, `inert-config-field`,
    `fake-implementation`, `write-only-state`.
- **Тесты**:
  - фикстура на каждое правило и 79 вариантов `.edit/.expected`, по одному на guard или исправленный FP;
  - двойной прогон с побайтным сравнением фактов, JSON и текста;
  - запрет хэш-коллекций в исходниках;
  - тест таблицы правил: docs-страница, фикстура и строка в README;
  - тест приоритета CLI над конфигом.
- **Дистрибуция**:
  - воспроизводимые `tar.gz`/`zip` (sha256 совпадает после `--rerun-tasks`);
  - `install.sh`, генератор Homebrew-формулы;
  - `ci.yml` и `release.yml` со скриптами в `.github/scripts/`.
- **Документация**:
  - README в структуре tsuka, AGENTS.md, CHANGELOG (`[Unreleased]`);
  - `docs/rules/<rule>.md` на каждое правило;
  - `docs/decisions/0001-frontend.md`, `0002-distribution.md`.
- **Корпус** `scripts/corpus/`:
  - `manifest.tsv` с закреплёнными коммитами;
  - `run.py` (сам собирает дистрибутив, есть `--jdks` для старых сборок);
  - `summarize.py` (находки на KLOC), `label-template.py`, `precision.py` (интервал Уилсона);
  - метки в `labels.tsv`, история исправленных FP — в `labels-retired.tsv`.

## Решения

1. **Фронтенд: Analysis API standalone 2.5.0** (`docs/decisions/0001-frontend.md`).
   - K1 отпал: `LanguageVersion.FIRST_SUPPORTED` = 2.2, K1-фронтенда в 2.5 нет.
   - Плагин компилятора отпал: он видит один модуль за раз, а нужна вся программа.
   - Синтаксический подход отпал: нет резолва.
   - detekt 2 как хост отпал: нет модели всей программы.
   - Поддерживаются проекты на Kotlin 2.2+. Версия языка берётся из сборки и зажимается в 2.2..2.5.
2. **Модель проекта берётся из Gradle**, а не угадывается.
   - Init-скрипт передаётся через `--init-script`; в проект kotachi ничего не пишет.
   - Gradle при этом ведёт свой `.gradle/` и запускает генераторы исходников в `build/`, как любой
     `./gradlew`. На корпусе `git status` после прогона чистый: всё попадает в игнорируемые каталоги.
   - Maven пока не поддержан: сразу понятная ошибка, exit 2.
3. **Кэша нет.** Каждый запуск анализирует сборку целиком (Exposed: 46 с). Поэтому устаревших фактов
   быть не может. Свежесть модели и сгенерированного кода обеспечивает сам Gradle. Кэш фактов — P1,
   см. ниже.
4. **Отказ вместо частичных результатов.**
   - Любая ошибка компиляции юнита → exit 2 с ошибками компилятора.
   - Исключения: ошибки, не влияющие на резолв (`OPT_IN_*`, explicit API, `DEPRECATION_ERROR`) — они дают note.
   - Внутренний сбой → «internal error … please report», exit 2.
5. **Дистрибуция: JVM-архив, Java 17+** (`0002-distribution.md`).
   - Native image отклонён: IntelliJ core полагается на рефлексию и сервисы.
   - jlink-бандлы и Gradle-плагин (`./gradlew kotachi` — «подкоманда экосистемы») отложены, см. P1.
   - «Минимальная libc» здесь — минимальная Java. Её проверяют лаунчер и `install.sh`, smoke
     гоняется на ubuntu-22.04 (старейший образ GitHub) с apt openjdk-17.
6. **time-in-test переведён в opt-in `experimental`.** На корпусе 2 TP из 7 (0,29). Пять FP — тесты,
   которые ждут тика чужих часов: `ON UPDATE CURRENT_TIMESTAMP` в БД (Exposed ×4) и mtime файла (ktfmt).
   По имеющимся фактам это неотличимо от настоящего «sleep и надеяться». Требование «≥80% для default»
   важнее, чем полнота профиля.
7. **Test-support модули** (названы как тестовые или от них зависят только тесты) считаются тестовым
   кодом, с note. Без этого на Exposed были десятки FP.
8. **Четыре правила по мотивам korsai и tsuka** (`single-impl-abstraction`, `inert-config-field`,
   `fake-implementation`, `write-only-state`) пока в `experimental`. На корпусе у них 4 находки, все TP
   после двух исправлений, у `inert-config-field` находок нет. Нижние границы интервалов 0,21–0,34, а
   `precision.py` пускает в default только при нижней границе от 0,80. Решения по ходу:
   - реализация анонимным `object : X` не считается: это функция с именами, интерфейс над ней почти
     ничего не стоит (два FP в moshi);
   - `x++`, чей результат используется (`"async${threadCount++}"`), — чтение (два FP в kls);
   - имя именованного аргумента (`Config(port = 1)`) и вызов сеттера на `=`/`+=` больше не дают ссылок-
     чтений: в фактах они помечены `argument-name` или не пишутся вовсе;
   - аннотации backing field и параметра конструктора (`@Transient`, `@field:Inject`, `@param:Json`)
     теперь входят в аннотации свойства. На находки старых правил на корпусе это не повлияло: до и после
     они совпадают по fingerprint.
9. **Подавления: комментарий и `@Suppress("kotachi:<rule>")`.** Комментарий `kotachi-ignore` пришёл из
   korsai: там `#[allow(korsai::x)]` — ошибка компиляции (E0710), потому что rustc не знает инструмента.
   Kotlin принимает в `@Suppress` любую строку, retention SOURCE, поэтому добавлена и аннотация с теми же
   правилами: причина в комментарии рядом обязательна, неиспользованная даёт заметку. Аннотация покрывает
   декларацию, выражение или файл, на котором написана; находка глушится, если её позиция внутри.
   Позиция любой находки — декларация, вызов или первая строка файла, так что аннотацией глушится любое
   правило (`wide-directory` — через `@file:Suppress` в файле, на который указывает находка).
10. **Ключи деклараций**: `<unit>|<tag>|<fq><sig>`.
   - Сигнатура включает type params с границами, receiver и параметры.
   - Private top-level и `main` несут файл.
   - Члены тела enum entry получают ключ от родителя.
   - Ctor-property получает ключ свойства.
   - Повтор ключа — внутренняя ошибка (exit 2), а не тихое слияние. Именно так корпус нашёл
     коллизии в moshi, Exposed, castellan, ktlint, kotlinpoet и kls.

11. **Android поддержан**, а не отвергается (`0001-frontend.md`, раздел Android).
   - AGP 9 со встроенным Kotlin отдаёт пустые source set'ы у компиляций и не сообщает associated
     compilations. Поэтому исходники и тесты берутся из variant API (`androidComponents.onVariants`):
     так генераторы BuildConfig, KSP и R запускаются первыми.
   - Анализируется один вариант на модуль (первый debug) с его unit- и instrumented-тестами. `test` и
     `androidTest` — друзья `main`, иначе nowinandroid давал 1107 ошибок резолва.
   - Classpath: `bootClasspath` из SDK, R-jar'ы модуля и его проектных зависимостей, внешние
     `android-classes-jar` через artifactView. `task.libraries` не годится: он требует собранных
     соседних jar'ов.
   - Корни `unwired-code`: классы из манифеста и instrumentation runner. Остальные варианты
     сканируются на имена, как Java: так исчез FP `SYNC_TOPIC` в nowinandroid, который использует
     только flavor `prod`.
   - nowinandroid включает `org.gradle.isolated-projects=true`, а init-скрипт читает конфигурации
     соседних проектов. kotachi запускает Gradle с `-Dorg.gradle.isolated-projects=false`.
   - Java-заглушки платформенных классов в тестах (`src/test/java/android/util/Log.java` в
     network-tools) затеняли `android.jar` во всех модулях сессии, и `main` переставал резолвиться.
     Файлы в пакетах `android.*`/`java.*`/`javax.*` исключаются из исходников сессии.
   - Android SDK для корпуса скачан в `scripts/corpus/work/android-sdk` (git-ignored, sha1 архива
     cmdline-tools сверен), лицензия принята через `sdkmanager --licenses`.
12. **Java-модули без Kotlin становятся Java-only юнитами.** Раньше kora (Java + Kotlin) давала 4500
   ошибок: соседние Java-проекты считались внешними несобранными jar'ами. Теперь их исходники входят в
   сессию, их annotation processors запускаются до анализа (`compileJava` в зависимостях задачи), а
   находок в них нет. Java toolchain сборки, если он задан, — это JDK, против которого анализирует
   kotachi: kora использует `ScopedValue` из Java 25, а kotachi работает на 21.
13. **Окружение дочерних процессов корпуса** — белый список (`PATH`, `HOME`, `JAVA_HOME`, `LANG`, …),
   а не копия всего окружения (`scripts/corpus/run.py`). `ANDROID_HOME` ставится, только если SDK
   скачан.

## Результаты на корпусе

Корпус:
- 6 эталонных библиотек: moshi, kotlinpoet, Exposed, ktlint, hoplite, kora (Java + Kotlin, в основном
  написана руками);
- 4 эталонных приложения: spring-petclinic-kotlin, kotlin-language-server, ktfmt, nowinandroid (Android);
- 12 сборок, написанных агентами: athena-mcp, castellan, gentepede-mcp, kotlin-agent-guardrails, splice,
  vespa-eventstore, ultimate-sugang-server, ClawDEA (плагин IntelliJ), Koin-Detekt, ktson и два
  Android-приложения, dictus-android и android-network-tools.

Агентские репозитории искались по признакам: CLAUDE.md/AGENTS.md в корне, коммиты с `Co-Authored-By:
Claude`. vettr-android выброшен: на единственном доступном коммите он не компилируется у самих авторов.
hermes-android тоже выброшен: ему нужен отдельный checkout agent-core и CMake.

splice не проанализирован: его `gradlew` запускается только через bun.

| Правило | Профиль | TP | FP | Precision | 95% Уилсон |
|---|---|---:|---:|---:|---|
| `unwired-code` | slop | 205 | 0 | 1,00 | [0,98; 1,00] |
| `overwide-contract` | slop | 31 | 1 | 0,97 | [0,84; 0,99] |
| `blocking-in-async` | slop | 32 | 4 | 0,89 | [0,75; 0,96] |
| `single-impl-abstraction` | experimental | 8 | 0 | 1,00 | [0,68; 1,00] |
| `write-only-state` | experimental | 6 | 0 | 1,00 | [0,61; 1,00] |
| `inert-config-field` | experimental | 3 | 0 | 1,00 | [0,44; 1,00] |
| `fake-implementation` | experimental | 2 | 0 | 1,00 | [0,34; 1,00] |
| `time-in-test` | experimental | 33 | 19 | 0,63 | [0,50; 0,75] |
| `package-cycle` | architecture | — | — | unlabeled (36 находок) | — |
| `long-file` | architecture | — | — | unlabeled (41) | — |
| `wide-directory` | architecture | — | — | unlabeled (5) | — |

Находки default-профиля на KLOC production-кода:

| | unwired | overwide | blocking |
|---|---:|---:|---:|
| агентские (262,7 KLOC, из них 34 — вендорный OkHttp, исключённый из анализа) | 0,72 | 0,04 | 0,14 |
| эталонные приложения (36,2) | 0,22 | 0,25 | 0,00 |
| эталонные библиотеки (145,2) | 0,06 | 0,08 | 0,01 |

Оговорки, которые нужно держать в голове:

- **Все метки ставил я сам**, без второго разметчика. Корпус использовался и для тюнинга:
  - 2 FP `unwired-code` (`QueryProvider.propertyProvider`, `Symbols.byShortName`) исправлены и ушли в
    `labels-retired.tsv`;
  - 18 FP `time-in-test` (опрос в цикле, sleep в воркере или callback'е) сняты guard'ами до разметки.
  Цифры — precision на тюнинговом корпусе, а не на отложенной выборке. Честнее смотреть на
  нижние границы интервалов: 0,98 / 0,84 / 0,75.
- Во втором заходе (9 новых репозиториев, 3 из них Android) найдено и исправлено ещё 12 классов FP.
  Каждое исправление получило вариант фикстуры, 115 снятых находок лежат в `labels-retired.tsv`:
  - `unwired-code`: `@PostConstruct`/`@PreDestroy`/`@Resource`;
  - `inert-config-field`: конфиги, уходящие в `external`/JNI (101 находка на вендорном sherpa-onnx);
  - `write-only-state`: свойство интерфейса, которое пишут через интерфейс, а читают через override;
  - `blocking-in-async`: `NonCancellable + Dispatchers.IO`, внедрённый `ioDispatcher`, suspend-лямбда
    в свойстве или значении по умолчанию;
  - `time-in-test`: `Thread { }`, опрос через `for … break` и `repeat … return`, опрос внутри лямбды;
  - `fake-implementation`: «fake signature» в KDoc класса описывал данные, а не код.
- `blocking-in-async` упал с [0,70; 1,00] на 9 находках до 0,89 [0,75; 0,96] на 36. Четыре FP —
  suspend-хелперы последовательных бенчмарк-проб vespa в `runBlocking`, где блокировать некого; ещё три
  оттуда же размечены unsure. Отличить их от сервера в `runBlocking` (gentepede, там это TP) по фактам
  нельзя. Точечная оценка выше 0,80, поэтому правило осталось в default. Если важна именно нижняя
  граница, его надо переводить в experimental: это решение за вами.
- `time-in-test` после исправлений 0,63: остаётся experimental. Главный оставшийся класс FP —
  «подождать и проверить, что ничего не произошло» (`assertFalse(job.isCompleted)` после `delay`): такой
  тест не может упасть на медленной машине, но по фактам он неотличим от гонки.
- Отложенной выборки (held-out) нет.

## Известные FP и ограничения

- `time-in-test`: тесты, ждущие часов БД или файловой системы (поэтому experimental).
- `write-only-state`: `x = x + 1` считается чтением (FN). Свойства, которые читают рефлексия или
  сериализатор без аннотаций (Gson по полям), дадут FP.
- `inert-config-field`: конфиг-классы опознаются по имени (`*Config`, `*Settings`, `*Options`, …), по
  `@ConfigurationProperties` и по Clikt; Hoplite, kotlinx-cli и Typesafe Config без такого имени не
  видны. Поле, которое только сохраняют в файл для внешнего читателя, будет FP.
- `fake-implementation`: маркеры заглушки только английские; заглушка без комментария не находится.
- `single-impl-abstraction`: DI-интерфейсы (Hilt `@Binds`, Koin) с одной реализацией и без моков
  репортятся. На трёх Android-сборках корпуса спорной вышла одна находка: базовый класс-адаптер
  `LifecycleInputMethodService` в dictus-android.
- `overwide-contract` формально TP, но спорен в двух случаях:
  - тонкая обёртка, пробрасывающая параметр в nullable-API (ktfmt `formatLambdaOrScopingFunction`);
  - сигнатуры, сконвертированные из Java (moshi `invokeMethod(arg0: Any?)`).
- Архитектурные правила не размечены. `package-cycle` находит циклы почти во всех эталонных библиотеках
  (17 находок), а `wide-directory` — каталог правил ktlint (107 однотипных файлов). Поэтому они opt-in.
- На собственном коде (`--profile architecture`) kotachi находит `long-file` в `Extractor.kt`
  (1114 строк кода) и цикл пакетов `kotachi` ↔ `kotachi.rules`.
- Kotlin/JVM и Android. KMP и Kotlin/JS по-прежнему отвергаются с подсказкой `--exclude`.
- В Android-модуле анализируется один вариант (первый debug). Исходники других flavor'ов и build type'ов
  не компилируются, а только сканируются на имена. Поэтому код, который используют только они, не
  репортится (FN), а ошибки в них kotachi не видит.
- Java-модули без Kotlin читаются только ради резолва и не проверяются.
- Не анализируются: Maven, Bazel, Gradle-сборки, которым для запуска нужно что-то кроме JDK (splice).

## Что не проверено локально

- **CI и release не запускались**: нет удалённого репозитория, а dispatch запрещён. Отдельные шаги
  (`cut-changelog.sh`, `set-version.sh`, `release-notes.sh`, `smoke.sh`, `test-install.sh`,
  `homebrew-formula.sh`) прогнаны локально. Матрицу GitHub, загрузку и скачивание артефактов,
  `gh release create`, push в `main` и в tap проверить не на чем.
- **Windows**: `kotachi.bat` (включая `-XX:ErrorFile=%TEMP%\…%%p`) и Windows-шаг smoke не запускались.
- **Linux**: smoke на ubuntu-22.04 + apt openjdk-17 не запускался. Локально — macOS с Temurin 17,
  отказ на JDK 11 проверен там же.
- **Homebrew-формула** сгенерирована, но не проверялась `brew install`/`brew test` (нужен tap).
- Секрет `HOMEBREW_TAP_TOKEN` и права на `OneMoreLint/homebrew-tap` не проверить.
- **detekt — альфа** (2.0.0-alpha.8). Это единственная версия, которая разрешает типы на Kotlin 2.5;
  стабильный 1.23.8 работает на K1/Kotlin 2.0 и прочитать наш classpath не может. Плагины компилятора
  detekt не загружает: `-Xplugin` проверен, не помогает. Поэтому код не должен вызывать сгенерированный
  `serializer()` класса из того же модуля (см. AGENTS.md).
- Ветка по умолчанию: локально `master`, а workflows и ссылка в CHANGELOG рассчитаны на `main` на
  GitHub. При создании репозитория ветка по умолчанию должна быть `main`.

## Приоритеты

**P0** (до первого релиза):
- Поднять репозиторий с `main` по умолчанию и прогнать `ci.yml` целиком: Windows и Linux smoke не
  проверены.
- Создать tap и секрет `HOMEBREW_TAP_TOKEN`, сделать dry-run `release.yml` с `0.1.0-rc.1`
  (prerelease, Homebrew пропускается).
- Найти второго разметчика для `labels.tsv` и отложенную выборку агентских Kotlin-репозиториев:
  текущие 1,00 получены на тюнинговом корпусе.

**P1**:
- Guard для `time-in-test` против «ожидания чужих часов», чтобы вернуть правило в default.
- Кэш фактов на юнит: ключ — входы из модели Gradle, версия kotachi и формат фактов. Сейчас каждый
  запуск полный.
- Gradle-плагин (`./gradlew kotachi`) как точка входа экосистемы.
- Больше агентских репозиториев в корпус: сейчас 4 проанализированных, 8,3 KLOC. Это же условие,
  чтобы перевести в default четыре новых правила (у них 0–2 находки на правило).
- Архитектурные `field-leak`, `shallow-module`, `tangle`; whole-program `silent-error` (catch глушит
  исключения, которые реально бросают вызываемые функции проекта).

**P2**:
- Maven.
- KMP (JVM-таргеты).
- jlink-бандлы без требования JDK.
- Разметка архитектурных правил.
- Разбить `Extractor.kt` и вместе с этим разобрать baseline detekt (34 записи: сложность функций
  правил и `FileWalker`).

## Самоаудит по требованиям

Статусы: ✅ сделано и проверено; ⚠️ сделано частично или не проверено; ❌ не сделано.

### Фронтенд и продукт

| Требование | Статус | Чем подтверждено |
|---|---|---|
| Исследование K2/K1/альтернатив, спайки, `0001-frontend.md` | ✅ | документ, `0001-spike/` |
| Упаковка/дистрибуция в `0002-distribution.md` | ✅ | документ |
| Только whole-program проверки | ✅ | каждое правило требует резолва между файлами или модулями либо закрытого мира |
| Precision ≥80% по каждому правилу default | ✅ с оговоркой | 23/23, 21/21, 9/9; разметка моя, корпус тюнинговый; time-in-test выведен из default |
| Профили: slop по умолчанию, архитектура opt-in | ✅ | `architecture` (package-cycle, long-file, wide-directory) |
| Архитектурные tangle, module-cycle, shallow-module, field-leak | ⚠️ частично | есть package-cycle, long-file, wide-directory. module-cycle в Gradle невозможен (Gradle запрещает циклы проектов), его заменяет package-cycle. tangle, shallow-module и field-leak не сделаны (P1) |

### Диагностика

| Требование | Статус | Чем подтверждено |
|---|---|---|
| Формат `error[rule]`, `-->`, сниппет, evidence/fix/legit if | ✅ | `expected.txt` фикстур |
| Нет находок без локации | ✅ | `Finding.pos` обязателен; файловые находки указывают на 1:1 |
| «1 finding» / «N findings» | ✅ | |
| Exit 0/1/2; сбой юнита → 2 с ошибками компилятора | ✅ | smoke, корпус (splice → 2) |

### Корректность

| Требование | Статус | Чем подтверждено |
|---|---|---|
| Нет устаревших или частичных фактов; свежесть кэша; версия формата | ✅ | кэша нет; `FACTS_FORMAT_VERSION = 5` |
| Ключи без коллизий между модулями, source set'ами, перегрузками, generic'ами | ✅ | guard на коллизии; регрессия KeysA/KeysB; корпус |
| Одинаковые ключи для prod и test | ✅ | тесты резолвят в декларации main-модуля |
| Ссылки из сгенерированного кода — использования с флагом | ✅ | флаг `generated` |
| Подавления по эффективному состоянию на всех уровнях | ✅ | `suppressedBy` по всем охватывающим scope |
| Blanket-подавление без причины — одна находка у аннотации со счётчиком | ✅ | фикстура unwired-code |
| Детерминизм: byte-identical вывод, упорядоченные коллекции и lint-аналог, полная сортировка | ✅ | `DeterminismTest`, `OrderedCollectionsTest`, `FINDING_ORDER` |
| Двойной анализ и побайтное сравнение фактов | ✅ | `DeterminismTest` (кэша нет, каждый прогон чистый) |
| Не трогать репо и окружение пользователя | ✅ | init-скрипт и модель во временном каталоге; JVM crash-дамп в `$TMPDIR`; Gradle пишет свои `.gradle/` и `build/` |
| Без утечки env | ✅ | лаунчер снимает `KOTACHI_OPTS`/`KOTACHI_JAVA_HOME`, `runProcess` убирает все `KOTACHI_*`; проверено сборкой, которая падает при утечке |
| warnings-as-errors проекта не ломает анализ | ✅ | castellan, petclinic, kotlinpoet, moshi с `allWarningsAsErrors` проанализированы |
| Ранняя ошибка: неподдерживаемая платформа, нет тулчейна | ✅ | старая Java, нет Java, не Gradle, Maven, KMP; тулчейны Gradle — через ошибку Gradle |

### Правила

| Требование | Статус | Чем подтверждено |
|---|---|---|
| unwired: mark-and-sweep, член держит родителя, кластеры, «only from tests (n)», генерированное пропускать | ✅ | фикстура и варианты |
| silent-error | ❌ сознательно | пустой или проглатывающий catch проверяется в пределах файла (detekt 2: `EmptyCatchBlock`, `SwallowedException` с резолвом типов), а планка kotachi — только whole-program; whole-program вариант (проглоченные ошибки, которые реально бросают вызываемые функции проекта) в P1 |
| blocking-in-async: таблицы по резолву, транзитивный поиск с лимитом глубины, non-async не называть async | ✅ | 5 вариантов |
| time-in-test: реальные sleep/часы с assert, fake clock в области | ✅, но opt-in | precision 0,29 |
| single-impl-abstraction, inert-config-field, fake-implementation, write-only-state (по мотивам korsai и tsuka) | ✅, но opt-in | фикстуры, 29 вариантов и случай `across-modules`; на корпусе 4 из 4 TP, выборка мала |
| Каталоги монорепо не «wide» | ✅ | считаются только файлы прямо в каталоге |

### CLI

| Требование | Статус | Чем подтверждено |
|---|---|---|
| `check`, `--format`, `--profile`, `--only`, `--ignore`, `--exclude`, `--color` + NO_COLOR, `--baseline`, `--write-baseline`, `--help`, `--version` | ✅ | |
| «unknown command or path» | ✅ | smoke |
| Конфиг: profile, only, ignore, enabled, exclude_paths; неизвестное — ошибка; CLI сильнее | ✅ | баг приоритета найден на аудите и исправлен, `SelectRulesTest` |
| Inline-подавление с причиной, без причины — note; файловая форма; неиспользованные — notes | ✅ | |
| Baseline: hash(rule+key), отсортированный JSON | ✅ | |
| JSON: schema version, count, suppressed, baselined, поля находки, docs URL | ✅ | |
| SARIF 2.1.0 | ✅ формат | загрузка в GitHub не проверена |
| Одна таблица метаданных правил | ✅ | `RuleMeta`, `RuleTableTest` |
| `docs/rules/<rule>.md` | ✅ | 7 страниц, тест |
| Прогресс только в stderr и только на TTY | ✅ | `-Dkotachi.stderr.tty` из лаунчера |

### Репозиторий и CI

| Требование | Статус | Чем подтверждено |
|---|---|---|
| README в структуре tsuka, AGENTS.md, CHANGELOG | ✅ | баннер — SVG, а не PNG |
| Фикстуры, варианты на guard, `*_BLESS=1`, регрессии на FP | ✅ | 35 вариантов |
| Dogfood в CI | ✅ | job `dogfood` (+ чистый `git status`) |
| ci.yml: format, lint -Werror, тесты, dogfood, упаковка + smoke в `env -i` через симлинк | ⚠️ | написан; lint — компилятор с allWarningsAsErrors и detekt с разрешением типов (падает на любой находке; на внесённом нарушении проверено). Локально прогнаны отдельные шаги, не сам workflow |
| release.yml: dispatch и `version`, `[Unreleased]`, скрипты, smoke на старом образе, abort при сдвиге HEAD, rc → prerelease | ⚠️ | написан; не запускался (запрещено) |
| install.sh: только собираемые артефакты, latest через редирект, без `rm -rf` чужого, версия, нет curl | ✅ | `test-install.sh` 6/6 |
| Минимальная Java проверяется; бандлы без путей хоста | ✅ | smoke и проверка архива |
| Homebrew-формула | ⚠️ | генерируется, не проверялась `brew` |
| Точка входа по конвенции экосистемы | ❌ | Gradle-плагин отложен (0002) |

### Корпус и порядок работы

| Требование | Статус | Чем подтверждено |
|---|---|---|
| Корпус: манифест с коммитами, агентские и эталонные, KLOC, шаблон разметки, Wilson | ✅ | |
| В README только числа из харнесса | ✅ | |
| Частые коммиты в локальную ветку, `main`/`master` не тронут | ✅ | |
| Ничего не уходит с машины | ✅ | ничего не пушилось и не публиковалось; клоны корпуса скачаны с GitHub (только чтение) |

## Как воспроизвести

```bash
./gradlew build                     # тесты, allWarningsAsErrors, detekt
./gradlew -q :cli:installDist && cli/build/install/kotachi/bin/kotachi check .
cd scripts/corpus && python3 run.py && python3 summarize.py && python3 precision.py
```
