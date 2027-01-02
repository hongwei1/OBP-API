# OBP-API and Scala 3

This doc records the move of OBP-API to Scala 3: what stood in the way, what was done about each obstacle, and what is left.

It began as a plan on Dec 5, 2026 (S.R.), written when no move was decided. It was updated on Dec 9, 2026, after the work on the `build/scala-3-migration` branch (PR #2899) finished. The background sections keep their reasoning, and each says how its question was settled.

## Where things stand (December 2026)

On the `build/scala-3-migration` branch, obp-api and obp-commons are both compiled by Scala 3.3.8. The branch is waiting to be merged.

- **No Scala 2.13 library is left.** Every dependency is its Scala 3 build (`_3`). The Maven enforcer bans any `_2.13` artifact, and it bans `scala-reflect`, so neither can come back through a new dependency. `scala-library` has no suffix and is not affected: Scala 3 runs on the 2.13 standard library.
- **Libraries that were replaced.**
  - `lift-persistence` is the `lift-persistence_3` build of OpenBankProject/lift-persistence (v1.1.0).
  - `elastic4s` is the `_3` build (8.19.1).
  - `chill`, the Kryo serializer for Pekko, is replaced by `scala-kryo-serialization_3` (Kryo 5).
  - `scalameta` is removed. It had been used only by two lint checks, and even its newest Scala 3 build depends on modules (`common2`, `io`, `trees2`) that are published only for 2.13. The checks now read the source text with regular expressions: the role-name check in `ApiRole.scala` and the duplicate-message-number check in `ErrorMessages.scala` (asserted by `DuplicatedMessages`).
- **Lift Mapper.** No table uses Mapper any more. Every table is read and written through Doobie, and Liquibase creates the schema. obp-api has no `net.liftweb.mapper` import. It uses `lift-persistence_3` only for `Box` and a few utilities (`net.liftweb.common`, `util` and `db`).
- **ToolBox.** Scala code held in a string is compiled by the Scala 3 compiler (`DotcScalaCompiler`). This covers Dynamic Endpoints, the dynamic methods of the Internal Connector and ABAC rules written in Scala.
- **Runtime reflection.** `scala-reflect` is gone. It is the Scala 2 library, and cannot read the type information Scala 3 writes into class files (TASTy). Values and members are read with Java reflection (`JavaReflectUtils`). Declared types are read from TASTy: `ScalaSource` gives the members and constructor of a class as its source writes them, and `TypeShape` takes from it a type argument that Java erases, such as the `Int` of `Option[Int]`. `docs/scala3-reflection-triage.md` lists what Java reflection alone cannot tell.
- **JSON stays the same.** Snapshot tests compare endpoint responses with stored JSON (`obp-api/src/test/resources/api-contract`). The Resource Docs and Message Docs of every version were also compared byte for byte with their output before obp-commons moved to Scala 3.

## Steps taken

1. **Scala 2.13.** OBP-API moved from Scala 2.12 to 2.13 in August 2026. Scala 3 can use most libraries built for 2.13, so this was the first requirement. "Library check (December 2026)" below lists the exceptions we found.
2. **Our own Lift persistence library.** OBP-API no longer depends on the Lift framework. It uses `lift-persistence`, our own build of Lift's Mapper, database and utility code. OBP-API pins v1.1.0 from OpenBankProject/lift-persistence, which is published for Scala 2.13 and for Scala 3 (`lift-persistence_3`). The old Lift web framework (`lift-webkit`) is no longer on the classpath.
3. **http4s for all endpoints.** Every API version is now served by http4s, and no OBP source file uses Lift's web code (PR #2828).
4. **CEL for ABAC rules.** ABAC rules can be written in CEL instead of Scala (`rule_language` is `scala` or `cel`, with CEL the default in API Manager). This removes one of the reasons OBP-API compiles Scala code while it runs. See "CEL for ABAC rules" below.
5. **Doobie and Liquibase instead of Mapper.** All tables moved off Lift Mapper. See "Lift Mapper and Scala 3" below.
6. **Runtime reflection removed.** Swagger, OpenAPI and message docs, the connectors, the JSON serializers and the converters use Java reflection and explicit lists. The signatures of the Connector methods that dynamic code can implement are the same as before, except for 39 that scala-reflect had read wrongly from the Scala 3 class, such as `Object` in place of `Boolean`.
7. **The Scala 3 build.** obp-api and obp-commons compile with Scala 3.3.8, with the dependencies above.

## Scala code stored by a Scala 2 build

A server that runs stored Scala code needs both of these settings after the upgrade:

```
allow_user_generated_scala_code=true
allow_user_generated_scala_code_without_sandbox=true
```

The second one is new, because the Scala 3 build runs on a Java version that has no sandbox. With only the first one, every piece of stored code is refused with OBP-50021.

ABAC rules, dynamic resource docs, dynamic endpoints and Internal Connector methods are stored as source text and compiled while the server runs. `DotcScalaCompiler` tries, in this order, until one compiles:

1. Scala 3 without the indentation syntax (`-no-indent`), as Scala 2 read the code. Code that uses Scala 3 layout (a line ending in `then`, `do` or `:`, or an `end` marker) is compiled with it instead, and without it only when nothing accepts it that way, because `then` as a name can end a line.
2. Scala 3.
3. `-source:3.0-migration`, then the same with `scala.Predef.any2stringadd` imported.
4. The same tries again on a rewritten text: `then` and `export` used as names are put in backticks (and `inline` at the start of a line), `new { ... }` becomes `new scala.reflect.Selectable { ... }` and `new T { ... }` becomes `new T with scala.reflect.Selectable { ... }`, and `List[T] forSome { type T }` becomes `List[?]`.

5. A `==` or `!=` between any two types is accepted, as on Scala 2, such as a Char with a String in `verb.exists(_ == "GET")`, and gives what it gave there. In code with Scala 3 layout such a comparison is allowed with a `CanEqual` instance. A call through a structural type, such as `x.size` with `x: { def size: Int }`, gets `import scala.reflect.Selectable.reflectiveSelectable` in the same way.

The ABAC and dynamic endpoint templates of Scala 2 did not import `DynamicUtil.importStatements`, and those imports can change a result: with them `"abc"(1)` is a JSON lookup. So code that does not start with them is first compiled with all these tries without them, and only when nothing accepts it, with them.

Scala 3 joins a line that starts with an operator or a name in backticks and a space, such as `- 1`, to the line before it. In stored code such a line is a new statement, as on Scala 2, also in code that is written now.

Where no type is expected, Scala 2 gave the numbers in the branches of an `if`, `match` or `try`, and in repeated arguments, the largest of their types: `if (c) n else 2.5` with `n: Int` is a `Double`, and `List(1, 'a')` a `List[Int]`. Scala 3 does this for Int literals only. Stored code is typed as Scala 2 typed it, also code that is written now, unless it uses Scala 3 layout. The same holds for arguments that a method takes as one type: with `def f[T](a: T, b: T)` or `def f[T](a: T*)`, `f(n, 2.5)` takes `T` as `Double`.

Where an `Any` or `AnyVal` is expected of a value, Scala 2 kept the `1`, and stored code does so too: `val m: Map[String, Any] = Map("amount" -> (if (c) n else 2.5))` has the value `1`. The same holds for a `List`, `Option`, `Either` or tuple of `Any`, for one inside another, and for the arguments of a `Set` or `Array` of `Any`.

Scala 2 also took the type parameters of a call from what its result is expected to be, and stored code does so too. Both do so where the type parameter is covariant in the values that the call takes, as in `f[T](a: T)` or `f[T](a: List[T])`, and not for `f[T](s: Set[T])`. The `n` stays `1` in `val l: List[Any] = ids.map(id => if (c) n else 2.5)`, in `val m: Map[String, Any] = other + ("amount" -> (if (c) n else 2.5))`, and in `val r: Any = f(if (c) n else 2.5)` with `def f[T](a: T): T`. As on Scala 2, it becomes `1.0` where the argument is typed on its own, as in `x :: xs`, or in the first argument list of a method with two.

An `if`, `match` or `try` that an `Any` or an `AnyVal` is expected of has that type, as on Scala 2, and not the type that its branches have in common.

Where the call cannot be typed that way, Scala 2 typed it again without the expected type, and so does stored code: there is no `Numeric[Any]` for `val r: Any = f(if (c) n else 2.5)` with `def f[T](a: T)(implicit m: Numeric[T])`, so the `n` becomes `1.0`.

The numbers stay as they are where another argument has already said what the type parameter holds, as `List(n)` does in `f(List(n), n, 2.5)` with `def f[T](a: List[T], b: T, c: T)`. Where an argument beside the numbers asks for the larger type, as in `f(n, 2.5, (x: Double) => x)` with `def f[T](a: T, b: T, g: T => T)`, the `n` becomes a `Double`, as on Scala 2.

Of an overloaded method, Scala 2 took the expected type into the arguments only where one of the methods was left: one that takes as many arguments, with a function where one is written, and gives what can be what is expected. Stored code does the same. The `n` stays `1` in `val m: Map[String, Any] = other ++ Map("a" -> (if (c) n else 2.5))`, and it becomes `1.0` on both in `val l: java.util.List[Any] = java.util.List.of(if (c) n else 2.5)`, as several methods of `List.of` take one argument.

Branches of unrelated types give the `ClassTag` that they gave on Scala 2: `Any` for an `Int` and a `String`, `AnyVal` for an `Int` and a `Boolean`, and the trait that they share. Some cases name another class: two classes that share only what almost every class is give `java.io.Serializable` or `java.lang.Comparable`, where Scala 2 gave `Object`, because an array of them, such as `Array("a", BigDecimal(1))`, has to be one of that class. The values in such an array and what the code does with it are the same. Two case classes that extend the same trait give that trait, where Scala 2 gave `scala.Product`. Where no value says what the type is, as in `Array()`, the `ClassTag` is `Object`, where Scala 2 gave `Nothing`. `Array(null)` by itself has no `ClassTag`; write `Array[AnyRef](null)`.

An `if` without `else` whose value is used gives the value of its branch in stored code, as on Scala 2: `val r = if (c) n` is `n` when `c` holds, where Scala 3 makes it `()`.

Where two implicits of a contravariant type class fit, such as `Show[Any]` and `Show[Int]` for a `trait Show[-T]`, Scala 2 took the one with the more specific type, here `Show[Any]`, and Scala 3 takes the other. Stored code gets the one that Scala 2 chose.

A warning in the log, "Stored code compiled only in Scala 2 compatibility mode", names each piece of code that needed step 3, 4 or 5.

Code that extracts JSON into a `case class` of its own (`parse(text).extract[P]`) is compiled once more with the case classes and type aliases moved out of the method, because Scala 3 writes no generic signature for a class in a method and json4s needs one. This is done for a case class that has nothing but its parameters and uses nothing of the method.

An early initializer (`new { val a = 1 } with T`) is compiled with its values in a class of their own, which is constructed before the traits, so a trait reads them as it did on Scala 2. The class of the values gets the type parameters and parameter lists of the class that is defined, where the values use them. Where a parent is a class, or a value overrides one that a trait sets, the values are parameters of a class instead, which are set before the constructor of a parent runs; `class C extends { ... } with P` then gets its values from a second constructor of that class, so `C` is still constructed as it was declared. The arguments of a parent see the early values, as they did on Scala 2.

A `trait` with an early block is different: Scala 2 set its values with the trait itself, after the traits that it extends, so those read them as not yet set. Its values are written at the start of the body of the trait, which gives the same.

It has to be rewritten, by making `a` a parameter of the trait or a `lazy val`, where a parent is a class or a value is overridden, and the early block has a `var` whose type is not written and does not start with a literal, or a pattern other than one of plain names such as `val (a, b) = ...`.

A class or object declared in a method has the name that Scala 2 gave it, such as `P$1`, or `W$1$V$1$` for an object in a method of a local object: after compiling, `Scala2ClassNames` changes the names in the class files. The numbers follow the order in which the classes are written. `{ case ... }` as a `PartialFunction` is a class with the name `$anonfun$1`. Three cases differ. Scala 2 put the name of the method or function into that name where the `{ case ... }` is not the value of a `val` (`$anonfun$f$1`). A case class that is moved out of its method (see above) has the simple name `P$1` but a binary name without the number. And a type that stands at the top of the code, outside every method, is compiled as a member of the object around the code, so it is `Foo` where Scala 2 had `Foo$1`, and another class `Foo` in a method counts from 1.

A type at the top of the code can use the values and methods beside it, as it could on Scala 2, which compiled the code as one block. Such code is compiled with the type left where it is, after the other steps have refused it. If the name of such a value is also a name of `Predef` or of the imports that OBP adds, as `identity` is, or if the value is an implicit that Scala also has a default for, the other steps accept the code and take that one. This is only so at the top: ABAC rules, connector methods, message docs and endpoints all stand in a method or function.

A structural type call (`new { def x = 1 }.x`) goes through `scala.reflect.Selectable`, which the allowlist of `dynamic_code_obp_calls_are_restricted` refuses, as it refused Java reflection on Scala 2.

Under that allowlist, a pattern on a case class (`case BankRoutingJson(scheme, _)`) needs every field of the class listed, because Scala 3 also reads the fields matched by `_`.

Two more refusals are undone in the same way, by writing the text differently:

- Scala 2 added a missing `()` where the parameter is a Unit, an Any or a type parameter, so `f()` and `Future.successful()` passed the Unit value. They are compiled as `f(())`.
- A `case class` has no `tupled` or `curried` on its name. `P.tupled` is compiled as `_root_.scala.Predef.identity(P.apply _).tupled`.

`scala.reflect.runtime` was removed with scala-reflect. In stored code `code.api.util.dynamiccompiler.scala2reflect.runtime` stands in for it, and the name is replaced before the code is compiled. It has `TypeTag`, `WeakTypeTag`, `typeOf`, `weakTypeOf` and `typeTag`, and of a type its text, `=:=`, `<:<`, `dealias`, `typeArgs`, `typeConstructor`, `baseClasses`, `baseType` and `typeSymbol` with its name and kind. They give what they gave on Scala 2. Code that uses more, such as `decls`, `members`, `TypeRef` or `runtimeMirror`, has to be rewritten. The refusal of such code, and of code that imports `net.liftweb.mapper`, says so. The allowlist of `dynamic_code_obp_calls_are_restricted` refuses all of it, as it did on Scala 2.

Stored code also cannot use what was removed from OBP-API itself:

- Lift Mapper entities and queries (`By`, `find`, `save`), which are gone with Lift Mapper.
- The names of most Mapper entity classes, also where the code only uses them as a type. Use the trait of the entity instead. For example, `code.bankattribute.BankAttribute` becomes `BankAttributeTrait`, `AtmAttribute` becomes `AtmAttributeTrait` and `BankAccountRouting` becomes `BankAccountRoutingTrait`, all in `com.openbankproject.commons.model`. `code.userlocks.UserLocks` becomes `code.userlocks.UserLocksTrait`. Some entities have no trait, such as `MappedETag`, and stored code cannot name them any more.
- The helpers of `ReflectUtils` that took scala-reflect types or looked values up by name: `getType`, `typeTagToClass`, `classToSymbol`, `classToType`, `findMethod`, `invokeMethod`, `invokeConstructor`, `getPrimaryConstructor`, `getConstructorArgs`, `getValueByFieldName`, `getFieldsNameToValue`, `getNestedField`, `resetNestedFields`, `toSibling`, `toSiblings`, `toOthers`, `isSubtype`, `isTypeOf`, `isObpType` and the ones related to them. `getObject`, `getField`, `setField`, `isCaseClass`, `isObpClass`, `toOther` and `toValueObject` remain.

Stored code is compiled the first time it is used after each start. In a test on two processors with a 2 GB heap, one piece took about 0.1 seconds once the server was warm, and a refused one about 0.3 seconds. 400 different pieces that were compiled at the same moment were done in about 18 seconds, against about 15 seconds with Scala 2. Most of those pieces needed the built-in imports, so they were compiled twice. The compiler needs more memory than the Scala 2 one. In that test the heap peaked at between 1.2 and 1.5 GB with those 400 pieces, against about 0.7 GB with Scala 2, and about 250 MB stayed in use afterwards, against about 100 MB. The server keeps at most one compiler run per processor going, and frees a compiler after ten minutes without work.

An ABAC rule that does not compile denies access. The log has an ERROR with the rule's id and the compiler's message. To find such rules before or after an upgrade, send each one to the ABAC rule validation endpoint.

The rehearsal in `development/upgrade-rehearsal` upgrades a database that holds stored code, and checks that the code still gives the same results.

## Oracle databases used by a Scala 2 build

Oracle keeps an empty string as NULL. A Scala 2 build stored values such as the bank of a system
Role that way, and then could not find them again. The Scala 3 build stores an empty string as
`CHR(0)`, so it does not match those old rows either. They stay in the database unused. For example,
the first start creates a second `general` chat room beside the old one. Grant system Roles again
after the upgrade.

## One field name in GET /obp/v5.1.0/webui-props

Entries that come from the database now have the field `web_ui_props_id`. A Scala 2 build called it `webUiPropsId`. The new name is the one in the example of that endpoint and in its other versions. A client that reads the old name has to be changed.

## Column widths

The settings `account_id.length`, `uuid_string.length`, `medium_string.length` and `time_string.length` are no longer read. The database changelog now sets the width of each column. An upgraded database keeps the widths it already has. New tables and new installations use the widths in the changelog.

## The last day of a stored consent

A Scala 2 build kept the last day of a consent in a date column, so the consent could be used until that day was over. The column is a timestamp now. The first start moves each stored value to 23:59:59 of its day, and a consent expires when it did before.

A database that already started on an earlier Scala 3 build has midnight at the start of the day in those rows, and they are left as they are: a newer consent can end at that time exactly. Such a consent expires a day earlier than it did.

## Messages in Java serialisation

Two messages go on a RabbitMQ queue as serialised Java objects, `CreateBankAccount` and `UpdateBankAccount`. Both keep the serial version that the Scala 2 build gave them, so messages that are in a queue at the upgrade are still read, and a consumer built with the Scala 2 classes keeps working.

The Akka (Pekko) connector, `akka_vDec2018`, sends its messages the same way: every `OutBound...` and `InBound...` class and the classes inside them. Their serial versions differ between a Scala 2 and a Scala 3 build, so an adapter for this connector must be built with the Scala 3 `obp-commons` and upgraded at the same time as OBP-API.

## What stood in the way

OBP-API used two Scala 2 features that Scala 3 does not have, and one library that needed porting.

1. **Runtime reflection** (`scala.reflect.runtime`, `TypeTag`, `typeOf`): about 20 files looked inside case classes while the server runs, to find field names, field types and whether a field is an `Option` or a list. The main users were Swagger and OpenAPI generation (`SwaggerJSONFactory`, `JsonSchemaGenerator`), the connector code (`ConnectorEndpoints`, `bankconnectors/package.scala`, the connector generator), `CustomJsonFormats` and `ReflectionUtils`.
2. **ToolBox** (`scala.tools.reflect.ToolBox` in `DynamicUtil.scala`): compiles Scala code held in a string while the server runs. It was used by Dynamic Endpoints, the dynamic methods of the Internal Connector and ABAC rules written in Scala (`AbacRuleEngine` compiles each one).
3. **Lift Mapper**, the database layer (see "Lift Mapper and Scala 3" below).
4. **json4s**, the JSON library. Its 2.13 build cannot read `Option` of a number or a Boolean into a Scala 3 case class. Its Scala 3 build can, but it runs the Scala 3 compiler inside the server. See "Library check (December 2026)" below.

`DynamicUtil` can also run JavaScript (GraalVM Polyglot) and Java (a Java script engine) as well as Scala.

## Why Scala 3 dropped reflection and ToolBox

Scala 2 reflection is not a separate library. It is a slice of the Scala 2 compiler's own internals, made public. That had three costs:

- The compiler could not be changed without breaking everyone's reflection code, and Scala 3 is a new compiler.
- It was slow, large and for a long time not safe to use from several threads at once.
- Macros were built on it, so they stayed "experimental" for ten years.

Scala 3 moves the work to compile time instead. The compiler writes full type information into the class files (TASTy). Code can read a case class's fields while compiling (`scala.deriving.Mirror`, `inline`, quotes), which is faster and checked by the compiler. Compiling new code while the program runs is still possible, but only by bringing the Scala 3 compiler into the application on purpose.

## What was chosen

**For reflection (schemas, connectors, JSON):** Java reflection for names and values, and TASTy for the declared types that Java erases. This changes no code that works and no output. Compile-time derivation (`Mirror`, Magnolia) would have meant rewriting every schema and JSON format, and the Resource Docs and Message Docs had to stay byte for byte the same. Building schemas from the example JSON of each Resource Doc was also possible, but it would have changed the output.

**For user code compiled at runtime (Dynamic Endpoints, Internal Connector, ABAC):** the Scala 3 compiler is embedded (`DotcScalaCompiler`), so Scala stays the language of existing stored code. It is heavy and slow to start, and its API is not promised to stay stable. JavaScript (GraalVM) is still available, and for ABAC there is CEL. Running user-supplied Scala inside the server is hard to sandbox, and `DynamicUtil` keeps an allowed-methods list to limit it, so moving stored code to JavaScript or CEL would still lower a security risk.

## CEL for ABAC rules

CEL (Common Expression Language) is a small open-source language from Google for deciding yes or no from some data. Kubernetes, Google Cloud access conditions and Envoy use it for the same kind of job as OBP's ABAC rules. A rule looks like this:

```
has(account) && account.bank_id == bank.id && user.entitlements.exists(e, e.role == "CanSeeTransactions")
```

Why it suits ABAC:

- **It always finishes.** There are no loops, only built-in list checks (`exists`, `all`, `filter`, `map`), so a rule cannot hang the server.
- **It has no side effects.** A rule cannot reach files, the network or the database, so it is sandboxed by the language itself.
- **Rules are checked when saved.** OBP declares the variables a rule may use and their types, and a rule with a mistake is refused at save time, not on a live request.
- **It is fast.** A rule is compiled once and each check takes microseconds.
- **It can be analysed.** The parsed rule is a tree, so checks such as "this rule is always true" become reliable instead of pattern matching on text.
- **It runs in many places.** There are implementations for Java (`dev.cel`, maintained by Google), Go (the reference one), C++, JavaScript and Rust, so other OBP components could check the same rule.

What has been built (merged into `develop`):

1. A documented view of the data a rule can see (`user`, `bank`, `account`, `transaction`, `customer`, their attributes and entitlements), instead of passing internal Scala objects.
2. Money: CEL has whole numbers and floating-point numbers but no decimal type. Amounts are numbers with up to 15 significant digits, which compare exactly with a literal such as `10000`. Rules should compare amounts, not add them up.
3. Any error while checking a rule (for example a missing field) counts as "deny".
4. Each rule records its language, `scala` or `cel`. CEL is the default for new rules in API Manager.

Still to do:

1. Add OBP functions where they make rules clearer, for example `user.hasRole("CanSeeTransactions")`.
2. Offer a way to rewrite existing Scala rules in CEL, and keep the Scala engine only until they have moved.

## Lift Mapper and Scala 3

Lift Mapper was OBP-API's database layer: about 140 entities, and about 300 source files that imported `net.liftweb.mapper`. It worked well, and the problem was never what it can do. The problem was that upstream Lift is rarely released, and that the Scala 3 compiler crashes on Mapper's entity pattern (`object X extends class X`), so a Scala 3 build could not hold Mapper entities at all. `docs/scala3-lift-mapper-blocker.md` has the analysis and the routes that were weighed.

The route taken was to remove Mapper, not to work around it:

- Every table is read and written through Doobie.
- Liquibase creates the schema from one changelog, for every supported database.
- What is left of Lift is `lift-persistence_3`, our own Scala 3 build, which supplies `Box` and a few utilities. obp-api has no `net.liftweb.mapper` import.

The Scala 3 flip was sequenced after this work, because removing Mapper deleted the blocker instead of containing it.

## Library check (December 2026)

This is step 1 of "Steps that were planned" below. It was run on `develop`, which was still Scala 2.13, before that branch moved. Where it says what OBP-API uses, it means `develop` at that time. The `scala3-compat-check/` project tries the libraries OBP-API uses from Scala 3. It uses the versions in OBP-API's pom on `develop` as of 12 December 2026. Earlier versions were tried too, and the notes below say where they differ. Its README says how to run it. Each check was also compiled with Scala 2.13, where all of them pass. So a failure under Scala 3 is not a mistake in the check.

Compilers tried: Scala 3.3.8 (the long-term support release), 3.7.2 and 3.8.4, on JDK 25 with Maven 3.9.16 and scala-maven-plugin 4.9.5. All three gave the same result in every check.

| Library | Version tried | Result under Scala 3 | Way round it |
|---|---|---|---|
| `lift-persistence` (Mapper) | `lift-persistence_2.13` v1.1.0 | An entity does not compile | Use `lift-persistence_3` v1.1.0 |
| json4s | `json4s-native_2.13` 4.1.1 | Works, except `Option` of a number or a Boolean | Use `json4s-native_3` 4.1.1 with `scala3-staging` |
| OBP macros module | `macros_2.13` v1.0.0-alpha.4 | Refused at compile time | Not needed: OBP-API no longer uses it |

There is no lift-json to test any more. OBP-API moved to json4s, and `lift-persistence` no longer contains `net.liftweb.json`.

### Mapper

OBP-API defines an entity as a class and a meta object of the same name: `class Pet extends LongKeyedMapper[Pet] with IdPK` and `object Pet extends Pet with LongKeyedMetaMapper[Pet]`. With the 2.13 build of v1.1.0, Scala 3 refuses the entity class:

```
Member method equals of mixin trait KeyedMapper is missing a concrete super implementation in class Pet.
```

With v1.0.5, which OBP-API used before, the same code crashes the compiler while it checks types:

```
assertion failure for net.liftweb.mapper.Mapper[...] & OwnerType <:< net.liftweb.mapper.Mapper[...], frozen = true
...
java.lang.AssertionError: assertion failed
  at dotty.tools.dotc.core.Types$LazyRef.ref(Types.scala:3165)
  at dotty.tools.dotc.core.TypeComparer.glbArgs(TypeComparer.scala:2413)
```

Each version gives the same output on 3.3.8, 3.7.2 and 3.8.4. The crash confirms what the `build/scala-3-migration` branch found earlier. Scala 3 cannot use the 2.13 build of the keyed Mapper classes (`KeyedMapper`, `KeyedMetaMapper`) to define an entity. A newer compiler does not help.

There is a way round it. Version v1.1.0 also has a Scala 3 build, `lift-persistence_3`. It comes from pull request OpenBankProject/lift-persistence#3 and is published on JitPack. With it, the same entity compiles on all three compilers. The check then creates the table in H2, saves a row and reads it back. The main change is in `FieldFinder`, which finds an entity's mapped fields by their declared type instead of calling them.

So Mapper does not rule out Scala 3. OBP-API already uses v1.1.0 for Scala 2.13, so a Scala 3 build would take `lift-persistence_3` of the same version. The check covers one small entity. It has not compiled OBP-API's own entities.

### json4s

The 2.13 build of json4s parses JSON and writes case classes back to JSON. It can also extract JSON into Scala 3 case classes with strings, numbers, `BigDecimal`, nested case classes, lists, `Option[String]` and default values.

It cannot extract a field whose type is `Option` of a number or a Boolean, such as `Option[Int]`, `Option[Long]`, `Option[Double]` or `Option[Boolean]`. For those, json4s reads the type from information that only the Scala 2 compiler writes into class files. With a Scala 3 case class it fails:

```
org.json4s.package$MappingException: Can't find ScalaSig for class check.POptInt
```

The whole extraction fails, not just that field. OBP-API's main sources mention these types about 380 times in 126 files, although not all of them are in JSON case classes.

json4s 3.6.12, which OBP-API used before, and the Scala 3 build of 4.0.7 fail in the same way.

The Scala 3 build of 4.1.1 does extract them, including into case classes defined inside an object. It needs `scala3-staging` added as a dependency. That library runs the Scala 3 compiler while the program runs. Without it, the extraction fails with `NoClassDefFoundError: scala/quoted/staging/package$`.

### Macros module

Until December 2026, OBP-API called `CacheKeyFromArguments.buildCacheKey` from the macros module 26 times in 16 files. It is a Scala 2 macro, and Scala 3 cannot run Scala 2 macros. Compiling a call to it fails on all three compilers:

```
Scala 2 macro cannot be used in Dotty. See https://docs.scala-lang.org/scala3/reference/dropped-features/macros.html
```

There is no Scala 3 version of the module. OBP-API no longer needs one: pull request hongwei1/OBP-API#135 removed the macro. An ordinary function, `CacheKey(...)`, now builds the same keys, and it does not depend on the Scala version.

### One build detail

From Scala 3.8, the standard library is published as `scala-library` 3.8 instead of reusing the 2.13 one. A Maven build that also has 2.13 libraries can pick `scala-library` 2.13 and then fail while running with `NoClassDefFoundError: scala/deriving/Mirror$Product`. The check project sets the version of `scala-library` itself to avoid this.
## Steps that were planned

The first plan listed these steps, from cheapest to most expensive. Each had to work on Scala 2.13 and change nothing for users. This is how each one ended.

1. **Test the libraries under Scala 3.** Done. It showed that Mapper was a blocker, which led to its removal.
2. **Turn on Scala 3 warnings** with `-Xsource:3` on 2.13. Not needed. The code moved to Scala 3 directly.
3. **Count stored Scala code.** Still open. Find out how many deployments store Scala code in Dynamic Endpoints, Internal Connector methods and ABAC rules. If few do, offer JavaScript and CEL as the replacements and drop the embedded Scala 3 compiler.
4. **Remove runtime reflection.** Done (see "Steps taken").
5. **Check JSON stays the same.** Done. Tests compare each endpoint's response byte for byte with the current one. STABLE versions must not change, and these tests prove they have not.
6. **Keep dependencies on Scala 3-ready versions.** Done for the move, and now enforced: a `_2.13` dependency fails the build. When a library is upgraded, check that it has a `_3` build, and replace any that never will.

Not in scope: changing any API behaviour, renaming endpoints or rewriting working code just for Scala 3 style.
