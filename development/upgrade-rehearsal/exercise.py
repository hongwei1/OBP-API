#!/usr/bin/env python3
"""Uses OBP-API over HTTP before and after an upgrade, and compares what it answers.

  seed      on the older build: imports the sandbox data, grants every role, and stores dynamic code
  checks    on either build: runs the stored code, logs in, reads and writes; one line per check
  snapshot  on either build: calls the GET endpoints the build documents and stores the answers
  compare   reports the differences between the checks and snapshots of the two builds
  connector-replies  records what the API answers when the bank replies in different ways
  akka      asks with the local and with the akka connector
  account-lists  refreshes users from a bank of our own and signs in through Gateway Login
  writes    sends every documented POST and PUT with its example body, then the DELETEs, and stores the answers
  compare-writes  reports where the two builds answered the same request differently

Only the Python standard library is used. The state file holds the logins of a throwaway server.
"""
import argparse, base64, concurrent.futures, hashlib, hmac, http.server, importlib, json, os, queue, re, subprocess, sys, tempfile, threading, time, urllib.error, urllib.parse, urllib.request, uuid

ADMIN = "rehearsal.admin"
BANK, OTHER_BANK = "obp-bank-x-gh", "obp-bank-y-gh"
# The bank id under which Roles for system level Dynamic Entities are granted.
SYSTEM_SPACE = "SYS"


def call(base, method, path, body=None, token=None, headers=None, timeout=60):
    """Returns (status, parsed body). Status 0 means that no answer came."""
    # Paths come from files the older build wrote: never let one climb out of the API.
    if not path.startswith("/") or ".." in path.split("?")[0].split("/"):
        raise ValueError(f"not an API path: {path}")
    data = None if body is None else (body if isinstance(body, str) else json.dumps(body)).encode()
    request = urllib.request.Request(base + path, data=data, method=method)  # NOSONAR a local server, path checked above
    request.add_header("Content-Type", "application/json")
    if token:
        request.add_header("DirectLogin", f"token={token}")
    for name, value in (headers or {}).items():
        request.add_header(name, value)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            status, raw = response.status, response.read()
    except urllib.error.HTTPError as e:
        status, raw = e.code, e.read()
    except Exception as e:
        return 0, f"no answer: {type(e).__name__}: {e}"
    text = raw.decode("utf-8", "replace")
    try:
        return status, json.loads(text) if text else None
    except ValueError:
        return status, text


def short(value, size=300):
    text = value if isinstance(value, str) else json.dumps(value, sort_keys=True)
    return text if len(text) <= size else text[:size] + "..."


def login(base, state, username, password):
    header = f'username="{username}",password="{password}",consumer_key="{state["consumer_key"]}"'
    status, body = call(base, "POST", "/my/logins/direct", "", headers={"DirectLogin": header})
    if status != 201 or not isinstance(body, dict) or "token" not in body:
        raise RuntimeError(f"login of {username} answered {status}: {short(body)}")
    return body["token"]


# Scala 2 as people write it. Each snippet is a Boolean that is true. A snippet the older build itself
# refuses is left out, so a failure after the upgrade is always a change in behaviour.
SCALA_SNIPPETS = {
    "plain": 'authenticatedUser.userId.nonEmpty',
    "do-while": 'var i = 0; do { i += 1 } while (i < 3); i == 3',
    "procedure-syntax": 'var n = 0; def add(k: Int) { n += k }; add(2); n == 2',
    "symbol-literal": "val s = 'abc; s.name == \"abc\"",
    "name-enum": 'val enum = 1; enum == 1',
    "name-export": 'val export = 1; export == 1',
    "name-given": 'val given = 1; given == 1',
    "name-then": 'val then = 1; then == 1',
    "soft-name-using": 'val using = 1; using == 1',
    "soft-name-extension": 'val extension = 1; extension == 1',
    "auto-application": 'def size() = 3; size == 3',
    "empty-parens-on-java": '"abc".length() == 3 && "abc".length == 3',
    "eta-underscore": 'def twice(k: Int) = k * 2; val f = twice _; f(2) == 4',
    "lambda-without-parens": 'List(1, 2).map { x: Int => x + 1 } == List(2, 3)',
    "wildcard-type": 'val l: List[_] = List(1); l.size == 1',
    "existential-forSome": 'val l: List[T] forSome { type T } = List(1); l.size == 1',
    "varargs-splat": 'val l = List("a", "b"); List(l: _*) == l',
    "vararg-pattern": 'List(1, 2, 3) match { case List(a, rest @ _*) => rest.size == 2; case _ => false }',
    "refutable-val": 'val Some(x) = Option(1); x == 1',
    "refutable-for": 'val l: List[Any] = List(1, "a"); (for { (a: Int) <- l } yield a) == List(1)',
    "tuple-pattern-for": '(for ((a, b) <- List((1, 2), (3, 4))) yield a + b) == List(3, 7)',
    "implicit-val-untyped": 'implicit val factor = 3; def by(k: Int)(implicit f: Int) = k * f; by(2) == 6',
    "implicit-conversion": 'implicit def toText(i: Int): String = i.toString; val s: String = 5; s == "5"',
    "implicit-class": 'implicit class Doubled(i: Int) { def dbl = i * 2 }; 2.dbl == 4',
    "implicit-lambda": 'def run(f: Int => Int) = f(1); run { implicit x => x + 1 } == 2',
    "any2stringadd": 'val o: Any = 1; (o + "a") == "1a"',
    "octal-like-long": '1l == 1L',
    "numeric-widening": 'val d: Double = 1; val l: List[Double] = List(1, 2.5); d == 1.0 && l.head == 1.0',
    "xml-literal": 'val x = <a>1</a>; x.text == "1"',
    "string-interpolation": 'val a = 1; s"$a-${a + 1}" == "1-2" && f"$a%02d" == "01"',
    "return-in-def": 'def f(k: Int): Int = { if (k > 0) return 1; 2 }; f(1) == 1',
    "nested-return-in-lambda": 'def f(l: List[Int]): Int = { l.foreach(k => if (k == 2) return k); 0 }; f(List(1, 2)) == 2',
    "case-class-local": 'case class P(a: Int, b: String); P(1, "x").copy(a = 2) == P(2, "x")',
    "case-class-private-apply": 'case class P(a: Int); List(1, 2).map(P) == List(P(1), P(2))',
    "sealed-trait-local": 'sealed trait S; case object A extends S; case object B extends S; val s: S = A; (s match { case A => 1; case B => 2 }) == 1',
    "trait-with-early-init": 'trait T { val a: Int; val b = a + 1 }; val t = new { val a = 1 } with T; t.b == 2',
    "anonymous-class-member": 'val o = new { def hello = "hi" }; o.hello == "hi"',
    "anonymous-class-of-a-trait": 'trait T { def a = 1 }; val o = new T { def hello = "hi" }; o.hello == "hi" && o.a == 1',
    "anonymous-class-with-arguments": 'class C(val n: Int); trait U; val o = new C(3) with U { def more = n + 1 }; o.more == 4',
    "private-this": 'class C { private[this] val a = 1; def get = a }; new C().get == 1',
    "type-projection": 'trait O { type I = Int }; val i: O#I = 1; i == 1',
    "comparison-of-unrelated": 'val a: Any = 1; a == 1',
    "infix-method": 'val l = List(1, 2, 3); (l filter (_ > 1) map (_ * 2)) == List(4, 6)',
    "postfix-operator": 'import scala.language.postfixOps; val l = List(1, 2) size; l == 2',
    "try-catch-partial": 'val r = try { "x".toInt } catch { case _: NumberFormatException => -1 }; r == -1',
    "java-converters": 'import scala.collection.JavaConverters._; List(1, 2).asJava.size == 2',
    "jdk-collection-converters": 'import scala.jdk.CollectionConverters._; List(1, 2).asJava.size == 2',
    "breakout-view": 'List(1, 2).view.map(_ + 1).toList == List(2, 3)',
    "map-values": 'Map("a" -> 1).mapValues(_ + 1).toMap == Map("a" -> 2)',
    "either-projection": '(Right(1): Either[String, Int]).right.get == 1',
    "future-await": 'import scala.concurrent._; import scala.concurrent.duration._; import scala.concurrent.ExecutionContext.Implicits.global; Await.result(Future(1).map(_ + 1), 5.seconds) == 2',
    "lift-box": 'val b: Box[Int] = Full(1); (b match { case Full(x) => x; case _ => 0 }) == 1 && b.openOr(0) == 1',
    "lift-box-for": '(for { a <- Box(Some(1)); b <- Full(2) } yield a + b) == Full(3)',
    "date-and-bigdecimal": 'new java.util.Date(0).getTime == 0L && BigDecimal("1.10") + 1 == BigDecimal("2.10")',
    "regex-extractor": 'val R = "(\\\\d+)-(\\\\w+)".r; ("12-ab" match { case R(n, w) => n + w; case _ => "" }) == "12ab"',
    "collect-first": 'List(1, "a").collectFirst { case s: String => s } == Some("a")',
    "structural-type": 'import scala.language.reflectiveCalls; def close(c: { def hi: String }) = c.hi; close(new { def hi = "x" }) == "x"',
    "default-and-named-args": 'def f(a: Int = 1, b: Int = 2) = a - b; f(b = 1) == 0',
    "by-name": 'var n = 0; def twice(f: => Unit) { f; f }; twice { n += 1 }; n == 2',
    "partial-function-val": 'val pf: PartialFunction[Int, String] = { case 1 => "one" }; pf.isDefinedAt(1) && !pf.isDefinedAt(2)',
    "user-fields": 'userOpt.exists(u => u.name != null && u.provider != null && u.idGivenByProvider != null)',
    "entitlement-exists": 'authenticatedUserEntitlements.exists(e => e.roleName == "CanCreateEntitlementAtAnyBank")',
    "call-context": 'callContext.isDefined && callContext.exists(_.url.nonEmpty)',
    "obp-util": 'code.api.util.APIUtil.getPropsValue("no_such_prop", "x") == "x"',
    "obp-json-parse": 'import org.json4s._; implicit val formats: Formats = DefaultFormats; (com.openbankproject.commons.util.JsonAliases.parse("{\\"a\\":1}") \\ "a").extract[Int] == 1',
    "obp-json-write": 'import org.json4s._; import org.json4s.native.Serialization.write; implicit val formats: Formats = DefaultFormats; write(Map("a" -> 1)) == "{\\"a\\":1}"',
    "obp-provider-lookup": 'code.users.Users.users.vend.getUserByUserId(authenticatedUser.userId).map(_.userId).toOption == Some(authenticatedUser.userId)',
    "multi-line": 'val a = List(1, 2, 3)\n  val b = a\n    .filter(_ > 1)\n    .map { k =>\n      val twice = k * 2\n      twice + 1\n    }\n  b.sum == 12',
    "if-without-else": 'var n = 0\n  if (authenticatedUser != null)\n    n = 1\n  n == 1',
    "indentation-odd": 'val a = 1\n      val b = 2\n  a + b == 3',
}

ENDPOINT_BODY = '''
    val myUserId = pathParams("MY_USER_ID")
    val requestEntity = callContext.httpBody.filter(_.nonEmpty) match {
      case Some(rawBody) =>
        try {
          com.openbankproject.commons.util.JsonAliases.parse(rawBody).extract[RequestRootJsonClass]
        } catch {
          case e: MappingException =>
            return errorResponse(s"$InvalidJsonFormat ${e.msg}")
        }
      case None =>
        return errorResponse(s"$InvalidRequestPayload Current request has no payload")
    }
    %s
    val responseBody:ResponseRootJsonClass = ResponseRootJsonClass(s"${myUserId}_from_path", requestEntity.name, requestEntity.age, requestEntity.hobby)
    Future.successful {
      (responseBody, HttpCode.`200`(callContext.callContext))
    }
'''

JAVA_BODY = '''package code.api.util.dynamic;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
public class RehearsalJavaDoc implements Supplier<Function<Object[], Object>> {
    private Object apply(Object[] args) {
        @SuppressWarnings("unchecked")
        Map<String, String> pathParams = (Map<String, String>) args[1];
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("from_path", pathParams.get("MY_USER_ID"));
        return response;
    }
    @Override
    public Function<Object[], Object> get() { return this::apply; }
}
'''

# Reads an account through code the operator stored. The routing sends only this bank id to it.
CONNECTOR_BODY = '''
      Future.successful(
        Full((BankCommons(BankId("rehearsal-dynamic-bank"), "short", "full", "logo", "site", "OBP", "addr", "bic", "nid"), None))
      )
'''


def dynamic_doc(name, body, language="Scala"):
    return {
        "partial_function_name": name, "request_verb": "POST", "request_url": f"/{name}/MY_USER_ID",
        "summary": f"Rehearsal {name}", "description": f"Rehearsal {name}",
        "example_request_body": {"name": "Jhon", "age": 12, "hobby": ["coding"], "_optional_fields_": ["hobby"]},
        "success_response_body": {"my_user_id": "x", "name": "Jhon", "age": 12, "hobby": ["coding"], "_optional_fields_": ["hobby"]},
        "error_response_bodies": "OBP-50000: Unknown Error.,OBP-20001: User not logged in. Authentication is required!",
        "tags": "Rehearsal", "roles": "", "method_body": urllib.parse.quote(body, safe=""), "programming_lang": language,
    }


def seed(args):
    base, problems = args.base, []
    state = {"consumer_key": args.consumer_key, "admin_password": args.admin_password}

    def step(name, answer, *accepted):
        status, body = answer
        good = status in (accepted or (200, 201))
        print(f"SEED|{name}|{status}" + ("" if good else f"|{short(body)}"))
        if not good:
            problems.append(name)
        return body if good else None

    admin = state["admin_token"] = login(base, state, ADMIN, args.admin_password)
    me = step("current user", call(base, "GET", "/obp/v6.0.0/users/current", token=admin))
    state["admin_user_id"] = me["user_id"]

    def grant(role, bank=""):
        return call(base, "POST", f"/obp/v6.0.0/users/{state['admin_user_id']}/entitlements",
                    {"bank_id": bank, "role_name": role}, admin)

    step("grant CanCreateSandbox", grant("CanCreateSandbox"), 200, 201, 400, 409)
    with open(args.sandbox) as f:
        sandbox = json.load(f)
    step("sandbox import", call(base, "POST", "/obp/v6.0.0/sandbox/data-import", sandbox, admin, timeout=900))

    roles = step("list roles", call(base, "GET", "/obp/v6.0.0/roles", token=admin))["roles"]
    refused = []
    with concurrent.futures.ThreadPoolExecutor(6) as pool:
        wanted = [(r["role"], b) for r in roles for b in ([BANK, OTHER_BANK, SYSTEM_SPACE] if r["requires_bank_id"] else [""])]
        for (role, bank), (status, body) in zip(wanted, pool.map(lambda w: grant(*w), wanted)):
            if status not in (200, 201, 400, 409):
                refused.append(f"{role}@{bank}: {status} {short(body, 120)}")
    print(f"SEED|roles|{len(wanted)} asked, {len(refused)} refused {refused[:3]}")

    owner = next(u for a in sandbox["accounts"] if a["bank"] == BANK for u in sandbox["users"] if u["user_name"] == a["owners"][0])
    accounts = [a for a in sandbox["accounts"] if owner["user_name"] in a["owners"] and a["bank"] == BANK]
    state["owner"] = {"username": owner["user_name"], "password": owner["password"], "account": accounts[0]["id"],
                      "currency": accounts[0]["balance"]["currency"]}
    state["owner"]["token"] = login(base, state, owner["user_name"], owner["password"])
    state["second_account"] = next(a["id"] for a in sandbox["accounts"] if a["bank"] == BANK and a["id"] != accounts[0]["id"])
    target = next(a for a in sandbox["accounts"] if a["id"] != accounts[0]["id"] and a["balance"]["currency"] == state["owner"]["currency"])
    state["target"] = {"bank": target["bank"], "account": target["id"]}

    # ABAC rules: arbitrary Scala that is compiled again when the newer build first runs it.
    state["rules"] = {}
    for name, snippet in SCALA_SNIPPETS.items():
        code = "userOpt.isDefined && {\n  " + snippet + "\n}"
        status, body = call(base, "POST", "/obp/v6.0.0/management/abac-rules", {
            "rule_name": f"rehearsal {name}", "rule_code": code, "description": name,
            "policy": "account-access", "is_active": True}, admin)
        if status == 201:
            state["rules"][name] = {"id": body["abac_rule_id"], "code": code}
        else:
            print(f"SKIPPED|abac rule {name}|the older build refuses it: {status} {short(body, 200)}")
    print(f"SEED|abac rules|{len(state['rules'])} of {len(SCALA_SNIPPETS)} stored")
    if not state["rules"]:
        problems.append("abac rules")

    state["docs"] = {}
    for name, body, language in [
        ("rehearsalPlain", ENDPOINT_BODY % "", "Scala"),
        ("rehearsalDoWhile", ENDPOINT_BODY % "var i = 0; do { i += 1 } while (i < 3)", "Scala"),
        ("rehearsalJava", JAVA_BODY, "Java"),
    ]:
        stored = step(f"dynamic resource doc {name}", call(
            base, "POST", "/obp/v4.0.0/management/dynamic-resource-docs", dynamic_doc(name, body, language), admin))
        if stored:
            state["docs"][name] = stored.get("dynamic_resource_doc_id")

    step("connector method", call(base, "POST", "/obp/v4.0.0/management/connector-methods", {
        "method_name": "getBank", "programming_lang": "Scala",
        "method_body": urllib.parse.quote(CONNECTOR_BODY, safe="")}, admin))
    step("method routing", call(base, "POST", "/obp/v3.1.0/management/method_routings", {
        "method_name": "getBank", "connector_name": "internal", "is_bank_id_exact_match": True,
        "bank_id_pattern": "rehearsal-dynamic-bank", "parameters": []}, admin))

    for scope, path, records in [
        ("system", "/obp/v6.0.0/management/system-dynamic-entities", "/obp/dynamic-entity/rehearsal_system"),
        ("bank", f"/obp/v6.0.0/management/banks/{BANK}/dynamic-entities", f"/obp/dynamic-entity/banks/{BANK}/rehearsal_bank"),
    ]:
        entity = f"rehearsal_{scope}"
        step(f"dynamic entity {entity}", call(base, "POST", path, {
            "entity_name": entity, "has_personal_entity": True, "schema": {
                "description": "rehearsal", "required": ["name"], "properties": {
                    "name": {"type": "string", "example": "James"},
                    "number": {"type": "integer", "example": 698761728},
                    "price": {"type": "number", "example": 1.5},
                    "flag": {"type": "boolean", "example": True}}}}, admin))
        for bank in ([BANK] if scope == "bank" else [SYSTEM_SPACE]):
            for verb in ("Create", "Get", "Update", "Delete"):
                for role in (f"Can{verb}DynamicEntityRecord_{entity}", f"Can{verb}DynamicEntity_{entity}", f"Can{verb}DynamicEntity_System{entity}"):
                    grant(role, bank)
        for i in range(3):
            step(f"record {i} of {entity}", call(base, "POST", records, {
                "name": f"näme “{i}” 中文", "number": 9007199254740993 + i, "price": 0.1 + i, "flag": i % 2 == 0}, admin))

    state["ids"] = seeded_ids(base, state)
    with open(args.state, "w") as f:
        json.dump(state, f)
    if problems:
        print(f"SEEDFAIL|{len(problems)} step(s): {', '.join(problems)}")
    # A step that both builds refuse is reported, not fatal; without a login there is nothing to test.


def seeded_ids(base, state):
    """Ids of objects for the paths of the write requests. A kind that cannot be made is left out."""
    admin, owner, ids = state["admin_token"], state["owner"], {}
    status, body = call(base, "GET", "/obp/v6.0.0/resource-docs/v6.0.0/obp", token=admin, timeout=600)
    docs = body.get("resource_docs", []) if status == 200 else []
    examples = {d["operation_id"].rsplit("-", 1)[1]: d.get("example_request_body") for d in docs}

    def first(name, field, answer):
        status, body = answer
        value = body
        for key in field:
            value = value[key] if isinstance(value, list) and value or isinstance(value, dict) and key in value else None
        if isinstance(value, str):
            ids[name] = value
        else:
            print(f"SEED|id {name}|none: {status} {short(body, 160)}")

    account = f"/obp/v6.0.0/banks/{BANK}/accounts/{owner['account']}"
    first("TRANSACTION_ID", ("transactions", 0, "id"),
          call(base, "GET", f"/obp/v6.0.0/my/banks/{BANK}/accounts/{owner['account']}/transactions", token=owner["token"]))
    first("OTHER_ACCOUNT_ID", ("other_accounts", 0, "id"), call(base, "GET", f"{account}/owner/other_accounts", token=owner["token"]))
    first("ATM_ID", ("atms", 0, "id"), call(base, "GET", f"/obp/v6.0.0/banks/{BANK}/atms", token=admin))
    first("BRANCH_ID", ("branches", 0, "id"), call(base, "GET", f"/obp/v6.0.0/banks/{BANK}/branches", token=admin))
    first("CUSTOMER_ID", ("customer_id",),
          call(base, "POST", f"/obp/v6.0.0/banks/{BANK}/customers", examples.get("createCustomer"), admin))
    first("COUNTERPARTY_ID", ("counterparty_id",),
          call(base, "POST", f"{account}/owner/counterparties", examples.get("createCounterparty"), owner["token"]))
    first("PRODUCT_CODE", ("product_code",),
          call(base, "PUT", f"/obp/v6.0.0/banks/{BANK}/products/rehearsal-product", examples.get("createProduct"), admin))
    print(f"SEED|ids|{sorted(ids)}")
    return ids


# Snippets that use what Scala 3 no longer has, so the rule has to be rewritten (docs/SCALA_3.md).
# Their failure is reported and does not fail the rehearsal. Every other failure does.
NEEDS_A_REWRITE = {f"stored ABAC rule: {name}" for name in
                   ("name-export", "name-then", "existential-forSome", "trait-with-early-init", "anonymous-class-member")}


def checks(args):
    base = args.base
    with open(args.state) as f:
        state = json.load(f)
    results = {}

    def check(name, run):
        try:
            results[name] = {"ok": True, "detail": short(run() or "")}
        except Exception as e:
            results[name] = {"ok": False, "detail": short(str(e) or type(e).__name__, 900)}
        print(f"CHECK|{args.label}|{'ok' if results[name]['ok'] else 'FAILED'}|{name}|{results[name]['detail'][:400]}")

    def want(answer, *statuses):
        status, body = answer
        if status not in (statuses or (200, 201)):
            raise RuntimeError(f"answered {status}: {short(body, 600)}")
        return body

    def expect(condition, message):
        if not condition:
            raise RuntimeError(message)

    owner, admin = state["owner"], state["admin_token"]
    check("token issued by the older build still works (admin)", lambda: want(call(base, "GET", "/obp/v6.0.0/users/current", token=admin))["user_id"])
    check("token issued by the older build still works (owner)", lambda: want(call(base, "GET", "/obp/v6.0.0/users/current", token=owner["token"]))["user_id"])
    check("login with a password the older build stored (admin)", lambda: bool(login(base, state, ADMIN, state["admin_password"])) and "")
    check("login with a password the older build stored (owner)", lambda: bool(login(base, state, owner["username"], owner["password"])) and "")

    def wrong_password():
        status, _ = call(base, "POST", "/my/logins/direct", "", headers={
            "DirectLogin": f'username="{owner["username"]}",password="Wrong!Passw0rd",consumer_key="{state["consumer_key"]}"'})
        expect(status == 401, f"a wrong password answered {status}")
    check("login with a wrong password is refused", wrong_password)

    for name, rule in state["rules"].items():
        def run(rule=rule):
            body = want(call(base, "POST", f"/obp/v6.0.0/management/abac-rules/{rule['id']}/execute", {"user_id": state["admin_user_id"]}, admin, timeout=180))
            if body.get("result") is not True:
                status, why = call(base, "POST", "/obp/v6.0.0/management/abac-rules/validate", {"rule_code": rule["code"]}, admin, timeout=180)
                raise RuntimeError(f"result {body.get('result')}; validate says {status}: {short(why, 700)}")
        check(f"stored ABAC rule: {name}", run)

    for name in state["docs"]:
        def run(name=name):
            body = want(call(base, "POST", f"/obp/dynamic-endpoint/dynamic-resource-doc/{name}/user-1", {"name": "Jhon", "age": 12, "hobby": ["coding"]}, admin, timeout=180))
            expect("user-1" in json.dumps(body), f"unexpected answer {short(body)}")
            return body
        check(f"stored dynamic resource doc: {name}", run)

    def dynamic_bank():
        body = want(call(base, "GET", "/obp/v6.0.0/banks/rehearsal-dynamic-bank", token=admin, timeout=180))
        expect("full" in json.dumps(body), f"unexpected answer {short(body)}")
        return body
    check("stored connector method getBank", dynamic_bank)

    for records in ("/obp/dynamic-entity/rehearsal_system", f"/obp/dynamic-entity/banks/{BANK}/rehearsal_bank"):
        entity = records.rsplit("/", 1)[1]

        def stored(records=records, entity=entity):
            rows = want(call(base, "GET", records, token=admin))[f"{entity}_list"]
            seeded = [r for r in rows if r["name"].startswith("näme")]
            numbers = sorted(r["number"] for r in seeded)
            expect(numbers == [9007199254740993 + i for i in range(3)], f"numbers are {numbers}")
            expect(all("“" in r["name"] and "中文" in r["name"] for r in seeded), f"names are {[r['name'] for r in seeded]}")
        check(f"records of {entity} are unchanged", stored)

        def lifecycle(records=records, entity=entity):
            row = want(call(base, "POST", records, {"name": "new", "number": 1, "price": 1.5, "flag": True}, admin))[entity]
            key = row[f"{entity}_id"]
            want(call(base, "PUT", f"{records}/{key}", {"name": "changed", "number": 2, "price": 2.5, "flag": False}, admin))
            changed = want(call(base, "GET", f"{records}/{key}", token=admin))[entity]
            expect(changed["name"] == "changed" and changed["number"] == 2, short(changed))
            want(call(base, "DELETE", f"{records}/{key}", token=admin), 200, 204)
        check(f"create, update and delete a record of {entity}", lifecycle)

    account = f"/obp/v6.0.0/banks/{BANK}/accounts/{owner['account']}"

    def payment():
        def balance():
            return float(want(call(base, "GET", f"/obp/v6.0.0/my/banks/{BANK}/accounts/{owner['account']}/account", token=owner["token"]))["balance"]["amount"])
        before = balance()
        body = want(call(base, "POST", f"{account}/owner/transaction-request-types/SANDBOX_TAN/transaction-requests", {
            "to": {"bank_id": state["target"]["bank"], "account_id": state["target"]["account"]},
            "value": {"currency": owner["currency"], "amount": "1.25"}, "description": "rehearsal"}, owner["token"]))
        expect(body.get("status") == "COMPLETED", f"status is {body.get('status')}")
        expect(abs(before - balance() - 1.25) < 0.001, f"the balance went from {before} to {balance()}")
    check("payment changes the balance", payment)

    unique = str(int(time.time() * 1000))
    check("create a bank", lambda: want(call(base, "POST", "/obp/v6.0.0/banks", {
        "bank_id": f"rh{unique[-10:]}", "bank_code": "RHB", "full_name": "Rehearsal", "logo": "l", "website": "w",
        "bank_routings": [{"scheme": "BIC", "address": f"R{unique[-10:]}"}]}, admin)) and "")
    new_user = {"email": f"r{unique}@example.com", "username": f"rehearsal.{unique}", "password": "Rh!Passw0rd-2026", "first_name": "R", "last_name": "H"}
    check("create a user", lambda: want(call(base, "POST", "/obp/v6.0.0/users", new_user)) and "")

    with open(args.out, "w") as f:
        json.dump(results, f, indent=1)


DOC_VERSIONS = ["v3.1.0", "v4.0.0", "v5.0.0", "v5.1.0", "v6.0.0", "v7.0.0", "BGv1.3", "BGv2", "UKv3.1", "UKv4.0.1"]
# Endpoints that never end, or that change something although they are GETs.
NOT_CALLED = re.compile(r"stream|/logout|/signal/|/sse|webhook-test", re.I)


# Parameters a caller pages, sorts and filters listings with, also with values that are refused.
PAGING = ["limit=1", "limit=2&offset=1", "offset=100000", "limit=0", "sort_direction=ASC", "sort_direction=desc",
          "from_date=2000-01-01T00:00:00.000Z&to_date=2100-01-01T00:00:00.000Z", "from_date=2100-01-01T00:00:00.000Z",
          "from_date=2000-01-01T00:00:00Z", "from_date=2000-01-01", "to_date=2000-01-01T00:00:00.000Z",
          "limit=abc", "limit=-1", "offset=-1", "sort_direction=UP", "from_date=yesterday", "limit=1&limit=2",
          "limit=99999999999", "nonsense=1"]


def listings(owner):
    """(path, token of the owner or not, further parameters of this listing)"""
    bank = f"/obp/v6.0.0/banks/{BANK}"
    account = f"{bank}/accounts/{owner['account']}"
    return [
        (f"/obp/v6.0.0/my/banks/{BANK}/accounts/{owner['account']}/transactions", True, []),
        (f"{account}/owner/transactions", True, []),
        (f"{account}/owner/transaction-requests", True, []),
        (f"{account}/owner/other_accounts", True, []),
        (f"{account}/owner/counterparties", True, []),
        ("/obp/v6.0.0/my/accounts", True, ["account_type_filter=AC", "account_type_filter=AC&account_type_filter_operation=EXCLUDE",
                                          "account_type_filter=AC&account_type_filter_operation=WHAT"]),
        ("/obp/v6.0.0/users", False, ["sort_by=username", "sort_by=created_date", "sort_by=nothing", "locked_status=active",
                                     "locked_status=locked", "is_deleted=false", "is_deleted=maybe", f"username={ADMIN}",
                                     "email=ROBERT.X.0.GH%40example.com", "provider_provider_id=x", "role_name=CanCreateBank"]),
        ("/obp/v6.0.0/management/consumers", False, ["sort_by=app_name", "sort_by=created_date", "app_name=rehearsal",
                                                     "is_enabled=true", "created_by_user_id=rehearsal-none"]),
        ("/obp/v6.0.0/management/metrics", False, ["verb=GET", "verb=get", "anon=true", "anon=false", "correlation_id=none",
                                                   "duration=1", "include_app_names=x", "sort_by=url"]),
        ("/obp/v6.0.0/entitlements", False, ["role=CanCreateBank", "role_name=CanCreateBank", "role=CanCreateNothing"]),
        (f"{bank}/customers", False, []),
        (f"{bank}/atms", False, ["city=Berlin", "city=none"]),
        (f"{bank}/branches", False, ["city=Berlin", "city=none"]),
        (f"{bank}/products", False, ["tag=none"]),
        ("/obp/v6.0.0/banks", False, []),
    ]


def snapshot(args):
    base = args.base
    with open(args.state) as f:
        state = json.load(f)
    admin, owner = state["admin_token"], state["owner"]
    answers, paths = {}, {}

    documents = [f"/obp/v6.0.0/resource-docs/{v}/obp" for v in DOC_VERSIONS] + \
                [f"/obp/v6.0.0/resource-docs/{v}/swagger" for v in DOC_VERSIONS] + \
                [f"/obp/v6.0.0/resource-docs/{v}/openapi" for v in DOC_VERSIONS] + \
                [f"/obp/v6.0.0/message-docs/{c}" for c in ("rabbitmq_vOct2024", "rest_vMar2019", "stored_procedure_vDec2019")]
    for path in documents:
        status, body = call(base, "GET", path, token=admin, timeout=600)
        answers["GET " + path] = {"status": status, "body": body}
        if status == 200 and path.endswith("/obp"):
            for doc in body.get("resource_docs", []):
                if doc["request_verb"] == "GET":
                    paths[doc["specified_url"]] = doc["operation_id"]

    transactions = call(base, "GET", f"/obp/v6.0.0/my/banks/{BANK}/accounts/{owner['account']}/transactions?limit=1", token=owner["token"])[1]
    transaction = (transactions.get("transactions") or [{}])[0].get("id", "none") if isinstance(transactions, dict) else "none"
    known = {"BANK_ID": BANK, "ACCOUNT_ID": owner["account"], "VIEW_ID": "owner", "TRANSACTION_ID": transaction,
             "USER_ID": state["admin_user_id"], "USERNAME": ADMIN, "PROVIDER": "http%3A%2F%2F127.0.0.1%3A8080", "EMAIL": "robert.x.0.gh@example.com",
             "API_VERSION": "v6.0.0", "CONNECTOR": "rest_vMar2019", "SCHEME": "OBP"}
    known = {**state.get("ids", {}), **known}

    def one(template):
        path = "/".join(known.get(part, "rehearsal-none" if re.fullmatch(r"[A-Z][A-Z0-9_]+", part) else part) for part in template.split("/"))
        as_owner = "ACCOUNT_ID" in template or "/my/" in template or not template.startswith("/obp/")
        status, body = call(base, "GET", path, token=owner["token"] if as_owner else admin, timeout=60)
        return "GET " + template, {"status": status, "body": body}

    wanted = sorted(p for p in paths if not NOT_CALLED.search(p) and "/resource-docs/" not in p and "/message-docs/" not in p)
    with concurrent.futures.ThreadPoolExecutor(4) as pool:
        answers.update(pool.map(one, wanted))
    for path, as_owner, further in listings(owner):
        for query in PAGING + further:
            status, body = call(base, "GET", f"{path}?{query}", token=owner["token"] if as_owner else admin, timeout=60)
            answers[f"GET {path}?{query}"] = {"status": status, "body": body}
    statuses = {}
    for a in answers.values():
        statuses[a["status"]] = statuses.get(a["status"], 0) + 1
    print(f"SNAPSHOT|{args.label}|{len(answers)} answers, by status {dict(sorted(statuses.items()))}")
    with open(args.out, "w") as f:
        json.dump(answers, f)


def consent(args):
    """A consent of the owner, made on one build, so that both builds can be asked to honour it."""
    with open(args.state) as f:
        state = json.load(f)
    owner = state["owner"]
    token = login(args.base, state, owner["username"], owner["password"])
    status, body = call(args.base, "POST", "/obp/v6.0.0/my/consents/IMPLICIT",
                        {"everything": True, "views": [], "entitlements": []}, token)
    if status != 201:
        raise RuntimeError(f"the consent answered {status}: {short(body, 600)}")
    state.setdefault("consents", {})[args.label] = {"id": body["consent_id"], "jwt": body["jwt"], "token": token}
    with open(args.state, "w") as f:
        json.dump(state, f)
    print(f"CONSENT|{args.label}|{body['consent_id']}|{body['status']}")


def remaining(base, token):
    """The calls the rate limit headers say are left, or None when the answer has no such header."""
    request = urllib.request.Request(base + "/obp/v6.0.0/banks", method="GET")
    if token:
        request.add_header("DirectLogin", f"token={token}")
    try:
        with urllib.request.urlopen(request, timeout=60) as response:
            left = response.headers.get("X-Rate-Limit-Remaining")
    except urllib.error.HTTPError as e:
        left = e.headers.get("X-Rate-Limit-Remaining")
    return None if left is None else int(left)


def rate_limit_counters(order, admin, count):
    """Both builds count the calls of one caller in Redis. Calls sent to them in turn have to use up
    one count: the calls left go down by one each time."""
    base = order[0][1]
    status, consumer = call(base, "GET", "/obp/v6.0.0/consumers/current", token=admin)
    if status != 200:
        return [f"ROLLING|STATUS|the consumer of the admin|{status}|{short(consumer, 300)}"]
    limits = {f"per_{p}_call_limit": "-1" for p in ("second", "minute", "day", "week", "month")}
    status, body = call(base, "POST", f"/obp/v6.0.0/management/consumers/{consumer['consumer_id']}/consumer/rate-limits",
                        {"from_date": "2020-01-01T00:00:00Z", "to_date": "2099-01-01T00:00:00Z",
                         "per_hour_call_limit": "100000", **limits}, admin)
    if status != 201:
        return [f"ROLLING|STATUS|a rate limit for the consumer of the admin|{status}|{short(body, 300)}"]
    problems = []
    for name, token in (("a consumer", admin), ("an anonymous caller", None)):
        left = []
        for i in range(8):
            left.append(remaining(order[i % 2][1], token))
            count[0] += 1
        shown = f"{name}, {order[0][0]} and {order[1][0]} in turn: calls left {left}"
        print(f"ROLLING|COUNTER|{shown}")
        # -1 from both builds means that such a caller is not limited, so there is no count to share.
        if left != [-1] * 8 and (None in left or left != list(range(left[0], left[0] - 8, -1))):
            problems.append(f"ROLLING|STATUS|rate limit count of {shown}|the builds do not share one count|")
    return problems


def rolling(args):
    """Both builds serve the same database and Redis at once, as during a rolling upgrade. Each
    request goes to one build and then to the other, so the second one reads what the first cached."""
    with open(args.state) as f:
        state = json.load(f)
    admin, owner, key = state["admin_token"], state["owner"], state["consumer_key"]
    order = [("from", args.old), ("to", args.new)]
    if args.first == "to":
        order.reverse()
    problems, count = [], [0]

    def both(name, method, path, body=None, expected=None, **kwargs):
        got = {label: call(base, method, path, body, timeout=180, **kwargs) for label, base in order}
        count[0] += 1
        statuses = {label: answer[0] for label, answer in got.items()}
        failed = [label for label, status in statuses.items() if status == 0 or status >= 500]
        if statuses["from"] != statuses["to"] or (expected and statuses["from"] != expected):
            worst = "to" if statuses["from"] < statuses["to"] else "from"
            problems.append(f"ROLLING|{'SERVERERROR' if failed else 'STATUS'}|{name}|from {statuses['from']}, to {statuses['to']}|{short(got[worst][1], 500)}")
        return got

    for label, made in state["consents"].items():
        got = both(f"consent made on {label}", "GET", "/obp/v6.0.0/users/current", expected=200,
                   headers={"Consent-JWT": made["jwt"], "Consumer-Key": key})
        if len({a[1].get("user_id") for a in got.values() if a[0] == 200}) > 1:
            problems.append(f"ROLLING|STATUS|consent made on {label}|the builds name different users|")
        both(f"token issued on {label}", "GET", "/obp/v6.0.0/users/current", expected=200, token=made["token"])

    for records in ("/obp/dynamic-entity/rehearsal_system", f"/obp/dynamic-entity/banks/{BANK}/rehearsal_bank"):
        entity = records.rsplit("/", 1)[1]
        for label, base in order:
            other = next(b for l, b in order if l != label)
            status, row = call(base, "POST", records, {"name": f"made on {label}", "number": 1, "price": 1.5, "flag": True}, admin)
            if status != 201:
                problems.append(f"ROLLING|STATUS|create {entity} on {label}|{status}|{short(row, 400)}")
                continue
            record = f"{records}/{row[entity][entity + '_id']}"
            for where, method, expected in ((base, "GET", 200), (other, "GET", 200), (other, "DELETE", 200), (base, "GET", 404)):
                status, body = call(where, method, record, token=admin)
                count[0] += 1
                if status != expected and not (method == "DELETE" and status == 204):
                    problems.append(f"ROLLING|STATUS|{method} {entity} made on {label}, asked on {'it' if where == base else 'the other'}|{status}|{short(body, 400)}")

    problems += rate_limit_counters(order, admin, count)

    paths = {}
    for version in DOC_VERSIONS:
        status, body = call(args.new, "GET", f"/obp/v6.0.0/resource-docs/{version}/obp", token=admin, timeout=600)
        for doc in body.get("resource_docs", []) if status == 200 else []:
            if doc["request_verb"] == "GET" and not NOT_CALLED.search(doc["specified_url"]):
                paths[doc["specified_url"]] = doc["operation_id"]
    known = {"BANK_ID": BANK, "ACCOUNT_ID": owner["account"], "VIEW_ID": "owner", "USER_ID": state["admin_user_id"],
             "USERNAME": ADMIN, "API_VERSION": "v6.0.0", "CONNECTOR": "rest_vMar2019", "SCHEME": "OBP", **state.get("ids", {})}
    for template in sorted(paths):
        as_owner = "ACCOUNT_ID" in template or "/my/" in template or not template.startswith("/obp/")
        both(f"GET {template}", "GET", "/".join(
            known.get(part, "rehearsal-none" if re.fullmatch(r"[A-Z][A-Z0-9_]+", part) else part) for part in template.split("/")),
            token=owner["token"] if as_owner else admin)

    with open(args.out, "w") as f:
        f.write("\n".join(problems) + "\n")
    for line in problems[:80]:
        print(line[:900])
    print(f"ROLLINGSUMMARY|{args.first} asked first|{count[0]} requests, {len(problems)} differences")


# Fields of an outbound message that differ from one request to the next.
VOLATILE = re.compile(r"correlation_?id|session_?id|request_?id|timestamp|_?date$|time$|secret|token|jwt|challenge|hashed|answer|consumer_key|_millis$", re.I)


def normalised(value):
    if isinstance(value, dict):
        return {k: "<volatile>" if VOLATILE.search(k) else normalised(v) for k, v in value.items()}
    if isinstance(value, list):
        return [normalised(v) for v in value]
    if isinstance(value, str):
        value = re.sub(r"_vrp-[0-9a-f-]+", "<vrp view>", value)
        value = re.sub(r"ALIAS_[0-9A-F]{6}", "<alias>", value)
        value = re.sub(r"\b[0-9a-f]{64}\b", "<sha256>", value)
        value = re.sub(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<uuid>", value)
        value = re.sub(r"\d{4}-\d\d-\d\dT[0-9:.]+(Z|[+-]\d{4})?", "<date>", value)
    return value


def connector_battery(state):
    """API requests that reach the connector."""
    admin, owner = state["admin_token"], state["owner"]
    bank = f"/obp/v6.0.0/banks/{BANK}"
    account = f"{bank}/accounts/{owner['account']}"
    mine = f"/obp/v6.0.0/my/banks/{BANK}/accounts/{owner['account']}"
    ids = state.get("ids", {})
    battery = [
        ("GET", "/obp/v6.0.0/banks", None, admin), ("GET", bank, None, admin),
        ("GET", "/obp/v6.0.0/my/accounts", None, owner["token"]), ("GET", f"{mine}/account", None, owner["token"]),
        ("GET", f"{mine}/transactions", None, owner["token"]),
        ("GET", f"{account}/owner/transactions/{ids.get('TRANSACTION_ID', 'none')}/transaction", None, owner["token"]),
        ("GET", f"{account}/owner/other_accounts", None, owner["token"]),
        ("GET", f"{account}/owner/counterparties", None, owner["token"]),
        ("GET", f"{account}/owner/transaction-requests", None, owner["token"]),
        ("GET", f"{bank}/atms", None, admin), ("GET", f"{bank}/branches", None, admin),
        ("GET", f"{bank}/products", None, admin), ("GET", f"{bank}/customers", None, admin),
        ("GET", "/obp/v6.0.0/users/current/customers", None, owner["token"]), ("GET", "/obp/v6.0.0/cards", None, owner["token"]),
        ("POST", f"{account}/owner/transaction-request-types/SANDBOX_TAN/transaction-requests",
         {"to": {"bank_id": state["target"]["bank"], "account_id": state["target"]["account"]},
          "value": {"currency": owner["currency"], "amount": "0.01"}, "description": "connector messages"}, owner["token"]),
    ]
    battery += [("GET", path, None, token) for path, token in (
        (f"{bank}/atms/{ids.get('ATM_ID', 'none')}", admin), (f"{bank}/branches/{ids.get('BRANCH_ID', 'none')}", admin),
        (f"{bank}/products/{ids.get('PRODUCT_CODE', 'none')}", admin),
        (f"{bank}/customers/{ids.get('CUSTOMER_ID', 'none')}", admin),
        (f"{account}/owner/counterparties/{ids.get('COUNTERPARTY_ID', 'none')}", owner["token"]),
        (f"{account}/owner/other_accounts/{ids.get('OTHER_ACCOUNT_ID', 'none')}", owner["token"]),
        (f"{account}/owner/funds-available?amount=1&currency={owner['currency']}", owner["token"]),
        (f"{bank}/fx/EUR/USD", admin))]
    return battery


def connector(args):
    """Routes one connector method at a time to the REST connector, pointed at a server of our own,
    sends the same API requests and records what the connector would have sent to the bank."""
    with open(args.state) as f:
        state = json.load(f)
    admin, owner = state["admin_token"], state["owner"]
    received = []

    class Capture(http.server.BaseHTTPRequestHandler):
        def do_POST(self):
            raw = self.rfile.read(int(self.headers.get("Content-Length") or 0)).decode("utf-8", "replace")
            received.append((self.command, self.path, raw))
            answer = b'{"code": 500, "message": "captured"}'
            self.send_response(500)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(answer)))
            self.end_headers()
            self.wfile.write(answer)

        do_GET = do_PUT = do_DELETE = do_POST

        def log_message(self, *ignored):
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Capture)
    threading.Thread(target=server.serve_forever, daemon=True).start()

    status, docs = call(args.base, "GET", "/obp/v6.0.0/message-docs/rest_vMar2019", token=admin, timeout=600)
    if status != 200:
        raise RuntimeError(f"message docs answered {status}: {short(docs, 600)}")
    methods = sorted({d["process"].split(".")[-1] for d in docs["message_docs"]})

    battery = connector_battery(state)
    messages, routed = {}, 0
    for method in methods:
        status, routing = call(args.base, "POST", "/obp/v3.1.0/management/method_routings", {
            "method_name": method, "connector_name": "rest_vMar2019", "is_bank_id_exact_match": False, "bank_id_pattern": ".*",
            "parameters": [{"key": "url", "value": f"http://127.0.0.1:{server.server_port}/{method}"}]}, admin)
        if status != 201:
            print(f"SKIPPED|route {method}|{status} {short(routing, 200)}")
            continue
        routed += 1
        for verb, path, body, token in battery:
            del received[:]
            call(args.base, verb, path, body, token, timeout=60)
            sent = [r for r in received if r[1].startswith(f"/{method}")]
            if sent:
                raw = sent[0][2]
                try:
                    content = normalised(json.loads(raw)) if raw else None
                except ValueError:
                    content = raw
                messages[f"{method} <- {verb} {path.replace(owner['account'], 'ACCOUNT')}"] = content
        status, body = call(args.base, "DELETE", f"/obp/v3.1.0/management/method_routings/{routing['method_routing_id']}", token=admin)
        if status not in (200, 204):
            raise RuntimeError(f"routing of {method} could not be removed: {status} {short(body)}")
    server.shutdown()
    with open(args.out, "w") as f:
        json.dump(messages, f, indent=1, sort_keys=True)
    print(f"CONNECTOR|{args.label}|{routed} of {len(methods)} methods routed, {len(messages)} messages captured, "
          f"{len({k.split(' ')[0] for k in messages})} methods seen")


def compare_connector(args):
    with open(args.first) as f:
        first = json.load(f)
    with open(args.new) as f:
        new = json.load(f)
    lines = []
    for name in sorted(set(first) | set(new)):
        if name not in new:
            lines.append(f"MESSAGEGONE|{name}|only the older build sent it")
        elif name not in first:
            lines.append(f"MESSAGENEW|{name}|only the newer build sent it")
        elif first[name] != new[name]:
            found = [f"{path} {kind}: {short(x, 80)} -> {short(y, 80)}" for path, kind, x, y in differences(first[name], new[name])]
            lines.append(f"MESSAGEDIFF|{name}|{short('; '.join(found), 700)}")
    lines.append(f"CONNECTORCOMPARE|{len(set(first) | set(new))} messages, {len(lines)} differences")
    with open(args.out, "w") as f:
        f.write("\n".join(lines) + "\n")
    print("\n".join(lines[-60:]))


# The methods the adapter inside OBP-API answers (SouthSideActorOfAkkaConnector).
AKKA_METHODS = ["getAdapterInfo", "getBanks", "getBank", "checkBankAccountExists", "getBankAccount",
                "getCoreBankAccounts", "getCustomersByUserId", "getTransactions", "getTransaction"]


def akka(args):
    """Sends the same requests with the local connector and with the akka connector, whose adapter
    runs inside the same build, so that its messages are serialised and read back."""
    with open(args.state) as f:
        state = json.load(f)
    admin = state["admin_token"]
    battery = [r for r in connector_battery(state) if r[0] == "GET"]
    battery.append(("GET", "/obp/v6.0.0/adapter", None, admin))

    def ask():
        answers = {}
        for verb, path, body, token in battery:
            status, answer = call(args.base, verb, path, body, token, timeout=60)
            answers[f"{verb} {path.replace(state['owner']['account'], 'ACCOUNT')}"] = {"status": status, "body": normalised(answer)}
        return answers

    local, routed, answers = ask(), [], {}
    for method in AKKA_METHODS:
        status, routing = call(args.base, "POST", "/obp/v3.1.0/management/method_routings", {
            "method_name": method, "connector_name": "akka_vDec2018", "is_bank_id_exact_match": False,
            "bank_id_pattern": ".*", "parameters": []}, admin)
        if status != 201:
            print(f"SKIPPED|route {method}|{status} {short(routing, 200)}")
            continue
        routed.append(routing["method_routing_id"])
    for name, through in ask().items():
        answers[name] = {"status": through["status"], "as the local connector": through == local[name],
                         "body": None if through == local[name] else through["body"]}
    for routing_id in routed:
        call(args.base, "DELETE", f"/obp/v3.1.0/management/method_routings/{routing_id}", token=admin)
    with open(args.out, "w") as f:
        json.dump(answers, f, indent=1, sort_keys=True)
    differ = {name: a["status"] for name, a in answers.items() if not a["as the local connector"]}
    print(f"AKKA|{args.label}|{len(routed)} of {len(AKKA_METHODS)} methods routed, {len(answers)} requests, "
          f"{len(differ)} answered otherwise than with the local connector")
    for name, status in sorted(differ.items()):
        print(f"AKKA|{args.label}|{name}|{status}|{short(answers[name]['body'], 300)}")


def gateway_token(payload, secret="Cannot get your at least 256 bit secret"):
    """A Gateway Login token, signed with the secret that applies when none is configured."""
    def part(value):
        return base64.urlsafe_b64encode(value).rstrip(b"=").decode()
    signed = f"{part(json.dumps({'alg': 'HS256', 'typ': 'JWT'}).encode())}.{part(json.dumps(payload).encode())}"
    return f"{signed}.{part(hmac.new(secret.encode(), signed.encode(), hashlib.sha256).digest())}"


def account_lists(args):
    """A bank of our own answers getBankAccountsForUser with one list of accounts after another. After
    each, a user is refreshed and what that user may see is recorded. The same bank also answers the
    first sign in of a user through Gateway Login."""
    with open(args.state) as f:
        state = json.load(f)
    admin, owner = state["admin_token"], state["owner"]
    reply, asked = [{}], []

    class Bank(http.server.BaseHTTPRequestHandler):
        def do_POST(self):
            self.rfile.read(int(self.headers.get("Content-Length") or 0))
            asked.append(self.path)
            answer = json.dumps(reply[0]).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(answer)))
            self.end_headers()
            self.wfile.write(answer)

        def log_message(self, *ignored):
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Bank)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    status, docs = call(args.base, "GET", "/obp/v6.0.0/message-docs/rest_vMar2019", token=admin, timeout=600)
    if status != 200:
        raise RuntimeError(f"message docs answered {status}: {short(docs, 600)}")
    example = next(d["example_inbound_message"] for d in docs["message_docs"]
                   if d["process"].split(".")[-1] == "getBankAccountsForUser")

    status, routing = call(args.base, "POST", "/obp/v3.1.0/management/method_routings", {
        "method_name": "getBankAccountsForUser", "connector_name": "rest_vMar2019", "is_bank_id_exact_match": False,
        "bank_id_pattern": ".*",
        "parameters": [{"key": "url", "value": f"http://127.0.0.1:{server.server_port}/getBankAccountsForUser"}]}, admin)
    if status != 201:
        raise RuntimeError(f"routing answered {status}: {short(routing, 600)}")

    answers = {}

    def record(name, result):
        status, body = result
        if isinstance(body, dict):
            body = {k: v for k, v in body.items() if k != "duration_time"}
        answers[name] = {"status": status, "body": ordered(normalised(body))}
        print(f"BANKACCOUNTS|{args.label}|{name}|{status}|{short(answers[name]['body'], 200)}")

    def account(account_id, *views):
        return dict(example["data"][0], bankId=BANK, accountId=account_id, viewsToGenerate=list(views))

    def bank_says(*accounts):
        reply[0] = dict(example, status={"errorCode": "", "backendMessages": []}, data=list(accounts))

    first, second = owner["account"], state["second_account"]
    user = {"email": "rehearsal.lists@example.com", "username": "rehearsal.lists", "password": "Rh!Passw0rd-2026",
            "first_name": "R", "last_name": "L"}
    status, created = call(args.base, "POST", "/obp/v6.0.0/users", user)
    if status != 201:
        raise RuntimeError(f"no user: {status} {short(created, 600)}")
    token = login(args.base, state, user["username"], user["password"])

    def seen(step, headers=None, user_token=None):
        record(f"{step}: accounts", call(args.base, "GET", "/obp/v4.0.0/my/accounts", token=user_token, headers=headers))
        status, me = call(args.base, "GET", "/obp/v6.0.0/users/current", token=user_token, headers=headers)
        if status != 200:
            record(f"{step}: current user", (status, me))
            return
        status, permissions = call(args.base, "GET", f"/obp/v5.1.0/users/{me['user_id']}/entitlements-and-permissions", token=admin)
        record(f"{step}: permissions", (status, permissions))

    for step, accounts in [
        ("two accounts", [account(first, "owner", "accountant"), account(second, "owner")]),
        ("a view added and one removed", [account(first, "owner", "auditor"), account(second, "owner")]),
        ("an account removed", [account(second, "owner")]),
        ("a view that does not exist", [account(second, "owner", "rehearsal-none")]),
        ("an account that does not exist", [account(second, "owner"), account("rehearsal-new", "owner")]),
        ("the same account twice", [account(second, "owner"), account(second, "accountant")]),
        ("a view named _accountant", [account(second, "_accountant")]),
        ("no accounts", []),
        ("accounts back", [account(first, "owner"), account(second, "owner")]),
    ]:
        bank_says(*accounts)
        record(f"{step}: refresh", call(args.base, "POST", f"/obp/v3.1.0/users/{created['user_id']}/refresh", {}, admin))
        seen(step, user_token=token)

    payload = {"login_user_name": "rehearsal.gateway", "is_first": True, "app_id": "rehearsal-gateway-app",
               "app_name": "rehearsal gateway", "time_stamp": "19-06-2017:22:27:11:100", "cbs_token": "", "cbs_id": ""}

    def gateway(**changes):
        return {"Authorization": f'GatewayLogin token="{gateway_token(dict(payload, **changes))}"'}

    def signs_in(name, headers):
        record(name, call(args.base, "GET", "/obp/v6.0.0/users/current", headers=headers))

    bank_says(account(first, "owner"))
    signs_in("gateway first sign in, accounts from the REST connector", gateway(login_user_name="rehearsal.gateway.rest"))
    print(f"BANKACCOUNTS|{args.label}|the bank was asked {len(asked)} times")
    status, answer = call(args.base, "DELETE", f"/obp/v3.1.0/management/method_routings/{routing['method_routing_id']}", token=admin)
    if status not in (200, 204):
        raise RuntimeError(f"routing could not be removed: {status} {short(answer)}")

    # From here on the accounts come from the mapped connector.
    signs_in("gateway first sign in of a new user", gateway(login_user_name="rehearsal.gateway.new"))
    signs_in("gateway first sign in of the stored user", gateway())
    signs_in("gateway first sign in, is_first as text", gateway(is_first="true", login_user_name="rehearsal.gateway.text"))
    signs_in("gateway later sign in of the stored user", gateway(is_first=False))
    signs_in("gateway later sign in, unknown user", gateway(is_first=False, login_user_name="rehearsal.gateway.none"))
    signs_in("gateway other secret", {"Authorization": f'GatewayLogin token="{gateway_token(payload, "x" * 40)}"'})
    seen("gateway user", headers=gateway(is_first=False))

    server.shutdown()
    with open(args.out, "w") as f:
        json.dump(answers, f, indent=1, sort_keys=True)


def made_id(body, name):
    """The id called name anywhere in an answer, or an id that does not exist."""
    if isinstance(body, dict):
        if isinstance(body.get(name), str):
            return body[name]
        body = list(body.values())
    for value in body if isinstance(body, list) else []:
        found = made_id(value, name)
        if found != "rehearsal-none":
            return found
    return "rehearsal-none"


def record_flows(step, state, base, admin, sql):
    """Records that are made by one request and then changed, decided, read and deleted by others. Returns
    a function that makes them and one that finishes them. The administrator sends every request that has
    no other sender: step sends for the owner of the account unless it is given another token. sql runs a
    statement on the database of the build."""
    owner, user = state["owner"], state["owner_user_id"]
    bank, here = f"banks/{BANK}", f"banks/{BANK}/accounts/{owner['account']}"
    money = lambda value: {"currency": owner["currency"], "amount": value}

    def make(name, method, path, body=None, by=admin):
        return step(name, method, "/obp/" + path, body, by=by)

    def certificate(name):
        """A certificate that signs itself. Its key is not kept."""
        return subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", os.devnull, "-days", "30",
                               "-subj", f"/C=DE/O=Rehearsal/CN={name}"], check=True, capture_output=True, text=True).stdout

    def open_records(when):
        made, entity = {}, f"flow_{when}"
        keep = lambda key, id_name, body: made.__setitem__(key, made_id(body, id_name))
        customer = {"legal_name": f"Zoë {when}", "mobile_phone_number": "+49 30 901820", "email": "Zoe@Example.com",
                    "face_image": {"url": "https://example.com/face", "date": "2020-01-01T00:00:00Z"}, "date_of_birth": "1990-05-15",
                    "relationship_status": "single", "dependants": 1, "dob_of_dependants": ["2015-03-20"], "credit_rating": {"rating": "OBP", "source": "OBP"},
                    "credit_limit": money("10"), "highest_education_attained": "Master", "employment_status": "worker", "kyc_status": False,
                    "last_ok_date": "2025-01-01T00:00:00Z", "title": "Dr.", "branch_id": "DERBY6", "name_suffix": "Sr", "customer_type": "INDIVIDUAL"}
        for number in ("1", "2"):
            keep(f"customer {number}", "customer_id", make(f"{when}: customer {number}", "POST", f"v6.0.0/{bank}/customers", {**customer, "customer_number": f"{when}-{number}"}))
        make(f"{when}: user linked to customer", "POST", f"v4.0.0/{bank}/user_customer_links", {"user_id": user, "customer_id": made["customer 1"]})
        keep("customer link", "customer_link_id", make(f"{when}: customer link", "POST", f"v6.0.0/{bank}/customer-links", {
            "customer_id": made["customer 1"], "other_bank_id": BANK, "other_customer_id": made["customer 2"], "relationship_to": "spouse"}))

        password = "Rehearsal-" + uuid.uuid4().hex + "!"
        for version in ("v6.0.0", "v7.0.0"):
            name = f"flow.{when}.{version}@example.com"
            person = make(f"{when}: user, {version}", "POST", f"{version}/users", {
                "email": name, "username": name, "password": password, "first_name": "Zoë", "last_name": when}, by="")
            keep(f"user {version}", "user_id", person)
        keep("user attribute", "user_attribute_id", make(f"{when}: user attribute", "POST", f"v6.0.0/users/{user}/attributes",
                                                         {"name": f"level_{when}", "type": "STRING", "value": "premium"}))

        keep("group", "group_id", make(f"{when}: group", "POST", "v6.0.0/management/groups", {
            "bank_id": BANK, "group_name": f"group {when}", "group_description": "näme", "list_of_roles": ["CanGetCustomer"], "is_enabled": True}))
        keep("other group", "group_id", make(f"{when}: other group", "POST", "v6.0.0/management/groups", {
            "bank_id": BANK, "group_name": f"other group {when}", "group_description": "", "list_of_roles": ["CanCreateBranch"], "is_enabled": True}))
        for group in ("group", "other group"):
            keep(f"{group} request", "group_membership_request_id", make(f"{when}: request to join the {group}", "POST", "v7.0.0/my/group-membership-requests",
                                                                         {"group_id": made[group], "business_justification": "Rehearsal."}, by=None))
        keep("organisation", "organisation_id", make(f"{when}: organisation", "POST", "v7.0.0/my/organisations", {
            "name": f"Organisation {when}", "description": "Builds “apps”.", "website": "https://example.com"}, by=None))

        keep("regulated entity", "entity_id", make(f"{when}: regulated entity", "POST", "v5.1.0/regulated-entities", {
            "certificate_authority_ca_owner_id": "CY_CBC", "entity_certificate_public_key": "key", "entity_name": f"Entity {when}", "entity_code": f"PSD_{when}",
            "entity_type": "PSD_PI", "entity_address": "Straße 1", "entity_town_city": "Berlin", "entity_post_code": "13359", "entity_country": "DE",
            "entity_web_site": "https://example.com", "services": [{"CY": ["PS_010", "PS_020"]}]}))
        keep("regulated entity attribute", "regulated_entity_attribute_id", make(
            f"{when}: regulated entity attribute", "POST", f"v5.1.0/regulated-entities/{made['regulated entity']}/attributes",
            {"name": "limit", "attribute_type": "STRING", "value": "1234", "is_active": False}))
        keep("certificate", "regulated_entity_certificate_id", make(
            f"{when}: regulated entity certificate", "POST", f"v6.0.0/regulated-entities/{made['regulated entity']}/certificates",
            {"certificate_pem": state["certificates"][when]}))

        keep("tag", "endpoint_tag_id", make(f"{when}: endpoint tag", "POST", f"v4.0.0/management/{bank}/endpoints/OBPv4.0.0-getBanks/tags", {"tag_name": f"tag {when}"}))
        mapping = {"operation_id": f"OBPv4.0.0-dynamicEndpoint_POST_{when}", "request_mapping": {},
                   "response_mapping": {"name": {"entity": "FooBar", "field": "name", "query": "number"}}}
        keep("mapping", "endpoint_mapping_id", make(f"{when}: endpoint mapping", "POST", f"v4.0.0/management/{bank}/endpoint-mappings", mapping))
        keep("collection", "api_collection_id", make(f"{when}: API collection", "POST", "v4.0.0/my/api-collections",
                                                     {"api_collection_name": f"collection {when}", "is_sharable": True, "description": "näme"}, by=None))
        make(f"{when}: endpoint of the API collection", "POST", f"v4.0.0/my/api-collection-ids/{made['collection']}/api-collection-endpoints",
             {"operation_id": "OBPv4.0.0-getMapperDatabaseInfo"}, by=None)

        keep("mandate", "mandate_id", make(f"{when}: mandate", "POST", f"v6.0.0/{here}/mandates", {
            "customer_id": made["customer 1"], "mandate_name": f"mandate {when}", "mandate_reference": f"MND-{when}", "legal_text": "näme", "description": "",
            "status": "ACTIVE", "valid_from": "2026-01-01T00:00:00Z", "valid_to": "2099-01-01T00:00:00Z"}))
        keep("panel", "panel_id", make(f"{when}: signatory panel", "POST", f"v6.0.0/{bank}/mandates/{made['mandate']}/signatory-panels",
                                       {"panel_name": "Panel A", "description": "", "user_ids": [user]}))

        make(f"{when}: API product", "POST", f"v6.0.0/{bank}/api-products/flow-{when}", {"name": f"product {when}", "per_minute_call_limit": 1000, "tags": ["beta"]})
        consumer = make(f"{when}: consumer of the owner", "POST", "v5.1.0/my/consumers", {
            "app_type": "Web", "app_name": f"app {when}", "description": "näme", "developer_email": "Flow@Example.com",
            "redirect_url": "https://example.com/back", "company": "Rehearsal", "enabled": True}, by=None)
        keep("consumer", "consumer_id", consumer)
        keep("subscription", "api_product_subscription_id", make(f"{when}: API product subscription", "POST", f"v7.0.0/{bank}/api-products/flow-{when}/subscriptions",
                                                                 {"consumer_id": made["consumer"]}, by=None))
        keep("subscription attribute", "api_product_subscription_attribute_id", make(
            f"{when}: subscription attribute", "POST", f"v7.0.0/management/api-product-subscriptions/{made['subscription']}/attribute",
            {"name": "STRIPE", "type": "STRING", "value": "sub_1", "is_active": True}))
        keep("application", "account_application_id", make(f"{when}: account application", "POST", f"v3.1.0/{bank}/account-applications",
                                                           {"product_code": f"flow-{when}", "user_id": user}, by=None))

        permissions = [str(p) for p in (state.get("owner_permissions") or [])]
        view = {"description": "näme", "metadata_view": "", "is_public": False, "which_alias_to_use": "private", "hide_metadata_if_alias_used": False}
        make(f"{when}: custom view", "POST", f"v6.0.0/management/{here}/views", {
            **view, "name": f"_flow_{when}", "allowed_actions": sorted({
                *permissions, "can_create_direct_debit", "can_create_standing_order", "can_update_bank_account_label", "can_create_custom_view",
                "can_update_custom_view", "can_delete_custom_view", "can_get_custom_view"})})

        document = {"entity_name": entity, "has_personal_entity": True, "schema": {"description": "flow", "required": ["name"], "properties": {
            "name": {"type": "string", "example": "James"}, "status": {"type": "string", "example": "OPEN"}, "number": {"type": "integer", "example": 1}}}}
        keep("entity", "dynamic_entity_id", make(f"{when}: dynamic entity", "POST", f"v7.0.0/management/{bank}/dynamic-entities", document))
        for verb in ("Create", "Get", "Update", "Delete"):
            for role in (f"Can{verb}DynamicEntityRecord_{entity}", f"Can{verb}DynamicEntity_{entity}"):
                call(base, "POST", f"/obp/v6.0.0/users/{state['admin_user_id']}/entitlements", {"bank_id": BANK, "role_name": role}, admin)
        make(f"{when}: audit chain started", "POST", f"v7.0.0/management/{bank}/dynamic-entities/{made['entity']}/audit-chain")
        for number, status in enumerate(("OPEN", "CLOSED", "GONE", "HELD")):
            keep(f"record {status}", f"{entity}_id", make(f"{when}: record {status}", "POST", f"v7.0.0/{bank}/dynamic-entities/{entity}",
                                                          {"name": "näme “x”", "status": status, "number": number}))
        keep("personal record", f"{entity}_id", make(f"{when}: personal record", "POST", f"v7.0.0/{bank}/dynamic-entities/my/{entity}",
                                                     {"name": "mine", "status": "OPEN", "number": 9}))
        make(f"{when}: root of the audit chains sealed", "POST", "v7.0.0/management/dynamic-entity-audit-chains/root/seal")
        keep("file", "file_id", make(f"{when}: personal file", "POST", f"v7.0.0/{bank}/my/files", {
            "file_name": "näme.pdf", "media_type": "application/pdf", "content_base64": "JVBERi0xLjcKJcfsj6IK", "record_type": entity, "record_id": made["personal record"]}))
        keep("webhook", "webhook_id", make(f"{when}: dynamic entity webhook", "POST", f"v7.0.0/management/{bank}/dynamic-entities/{made['entity']}/web-hooks", {
            "url": "https://receiver.example.com/hooks", "events": ["CREATED"], "is_active": False, "description": "näme"}))
        for status, action, extra in (("CLOSED", "archive", {"archive_days": 10, "requires_approval": True}), ("GONE", "delete", {"requires_approval": False})):
            keep(f"policy {action}", "retention_policy_id", make(f"{when}: retention policy {action}", "POST", f"v7.0.0/management/{bank}/retention-policies", {
                "name": f"{action} {when}", "description": "näme", "resource_type": "dynamic_entity_record", "entity_name": entity, "date_basis": "updated",
                "condition": {"field": "status", "value": status}, "retain_days": 0, "action": action, "cascade": False, "enabled": True, **extra}))
        keep("run", "retention_run_id", make(f"{when}: retention run that waits for approval", "POST",
                                             f"v7.0.0/management/{bank}/retention-policies/{made['policy archive']}/runs", {"mode": "execute"}))
        keep("hold", "retention_hold_id", make(f"{when}: retention hold", "POST", f"v7.0.0/management/{bank}/retention-holds", {
            "resource_type": "dynamic_entity_record", "resource_id": made["record HELD"], "entity_name": entity, "reason": "complaint"}))

        for side in ("SELL", "BUY"):
            keep(f"{side} order", "order_id", make(f"{when}: market order {side}", "POST", f"v7.0.0/{here}/views/owner/market/orders",
                                                   {"side": side, "price": "25.0", "quantity": "10.0", "settlement_account_id": owner["account"]}, by=None))
        keep("trade", "trade_id", make(f"{when}: market match", "POST", f"v7.0.0/{here}/views/owner/market/matches", {
            "order_id": made["BUY order"], "counter_order_id": made["SELL order"], "amount": "5.0", "price": "25.0"}, by=None))
        keep("room", "chat_room_id", make(f"{when}: system chat room", "POST", "v6.0.0/chat-rooms", {"name": f"system room {when}", "description": ""}))
        keep("glossary", "title", make(f"{when}: glossary item", "POST", "v7.0.0/api/glossary", {"title": f"Rehearsal {when}", "description": "näme"}))
        keep("rule", "abac_rule_id", make(f"{when}: ABAC rule", "POST", "v6.0.0/management/abac-rules", {
            "rule_name": f"flow {when}", "rule_code": "authenticatedUser.emailAddress == \"nobody@example.com\"", "description": "", "policy": f"flow-{when}",
            "is_active": True, "rule_language": "cel"}))
        posted = {"value": money("7"), "description": f"historical {when}", "posted": "2020-01-01T01:01:01Z", "completed": "2020-01-01T01:01:01Z",
                  "type": "SANDBOX_TAN", "charge_policy": "SHARED"}
        keep("transaction", "transaction_id", make(f"{when}: historical transaction", "POST", "v3.1.0/management/historical/transactions", {
            **posted, "from": {"bank_id": BANK, "account_id": owner["account"]}, "to": {"bank_id": BANK, "account_id": state["second_account"]}}))
        make(f"{when}: historical transaction of the bank", "POST", f"v4.0.0/{bank}/management/historical/transactions",
             {**posted, "from_account_id": owner["account"], "to_account_id": state["second_account"]})
        keep("transaction attribute", "transaction_attribute_id", make(
            f"{when}: transaction attribute", "POST", f"v4.0.0/{here}/transactions/{made['transaction']}/attribute", {"name": "RENT", "type": "STRING", "value": "1"}))
        return made

    def close_records(when, made):
        entity, closed = f"flow_{when}", {}
        make(f"{when}: customer link changed", "PUT", f"v6.0.0/{bank}/customer-links/{made['customer link']}", {"relationship_to": "close_associate"})
        make(f"{when}: customer links read", "GET", f"v6.0.0/{bank}/customers/{made['customer 1']}/customer-links")
        make(f"{when}: customer link deleted", "DELETE", f"v6.0.0/{bank}/customer-links/{made['customer link']}")
        for version in ("v6.0.0", "v7.0.0"):
            make(f"{when}: user made with {version} read", "GET", f"v7.0.0/users/user-id/{made[f'user {version}']}")
            make(f"{when}: user made with {version} read by v6.0.0", "GET", f"v6.0.0/users/user-id/{made[f'user {version}']}")
        make(f"{when}: user attribute changed", "PUT", f"v6.0.0/users/{user}/attributes/{made['user attribute']}", {"name": f"level_{when}", "type": "STRING", "value": "enterprise"})
        make(f"{when}: user attribute read", "GET", f"v6.0.0/users/{user}/attributes/{made['user attribute']}")
        make(f"{when}: user locked", "POST", f"v5.1.0/users/{urllib.parse.quote(state['owner_provider'], safe='')}/flow.{when}.v6.0.0%40example.com/locks", {})

        make(f"{when}: join request approved", "POST", f"v7.0.0/management/group-membership-requests/{made['group request']}/approval", {"comment": "Welcome."})
        make(f"{when}: join request rejected", "POST", f"v7.0.0/management/group-membership-requests/{made['other group request']}/rejection", {"comment": "Näme."})
        make(f"{when}: own join requests", "GET", "v7.0.0/my/group-membership-requests", by=None)
        make(f"{when}: group memberships", "GET", f"v6.0.0/users/{user}/group-entitlements")
        make(f"{when}: member of the organisation", "POST", f"v7.0.0/my/organisations/{made['organisation']}/members",
             {"user_id": state["admin_user_id"], "member_role": "member"}, by=None)
        make(f"{when}: member made administrator", "PUT", f"v7.0.0/my/organisations/{made['organisation']}/members/{state['admin_user_id']}", {"member_role": "admin"}, by=None)
        make(f"{when}: organisation read", "GET", f"v7.0.0/my/organisations/{made['organisation']}", by=None)
        make(f"{when}: organisation suspended", "PUT", f"v7.0.0/management/organisations/{made['organisation']}/status", {"status": "suspended"})

        regulated = f"regulated-entities/{made['regulated entity']}"
        make(f"{when}: regulated entity attribute changed", "PUT", f"v5.1.0/{regulated}/attributes/{made['regulated entity attribute']}",
             {"name": "limit", "attribute_type": "STRING", "value": "5678", "is_active": True})
        make(f"{when}: regulated entity certificates", "GET", f"v6.0.0/{regulated}/certificates")
        make(f"{when}: regulated entity certificate deleted", "DELETE", f"v6.0.0/{regulated}/certificates/{made['certificate']}")
        make(f"{when}: regulated entity read", "GET", f"v5.1.0/{regulated}", by="")

        make(f"{when}: endpoint tag changed", "PUT", f"v4.0.0/management/{bank}/endpoints/OBPv4.0.0-getBanks/tags/{made['tag']}", {"tag_name": f"changed tag {when}"})
        make(f"{when}: endpoint mapping changed", "PUT", f"v4.0.0/management/{bank}/endpoint-mappings/{made['mapping']}", {
            "operation_id": f"OBPv4.0.0-dynamicEndpoint_POST_{when}", "request_mapping": {}, "response_mapping": {"balance": {"entity": "Brand", "field": "number", "query": "number"}}})
        make(f"{when}: endpoint mappings", "GET", f"v4.0.0/management/{bank}/endpoint-mappings")
        make(f"{when}: endpoints of the API collection", "GET", f"v4.0.0/my/api-collection-ids/{made['collection']}/api-collection-endpoints", by=None)
        make(f"{when}: signatory panel changed", "PUT", f"v6.0.0/{bank}/mandates/{made['mandate']}/signatory-panels/{made['panel']}",
             {"panel_name": "Panel B", "description": "näme", "user_ids": [user, state["admin_user_id"]]})
        make(f"{when}: mandate read", "GET", f"v6.0.0/{here}/mandates/{made['mandate']}")

        subscription = f"api-product-subscriptions/{made['subscription']}"
        make(f"{when}: subscription attribute changed", "PUT", f"v7.0.0/management/{subscription}/attributes/{made['subscription attribute']}",
             {"name": "STRIPE", "type": "STRING", "value": "sub_2", "is_active": True})
        for status in ("suspended", "active"):
            make(f"{when}: subscription made {status}", "PUT", f"v7.0.0/management/{subscription}/status", {"status": status})
        make(f"{when}: own subscription", "GET", f"v7.0.0/my/{subscription}", by=None)
        make(f"{when}: own subscription cancelled", "PUT", f"v7.0.0/my/{subscription}/status", {"status": "cancelled"}, by=None)
        make(f"{when}: account application accepted", "PUT", f"v3.1.0/{bank}/account-applications/{made['application']}", {"status": "ACCEPTED"})

        view, grant = f"_flow_{when}", {"user_id": state["admin_user_id"], "view": {"view_id": f"_flow_{when}", "is_system": False}}
        make(f"{when}: access to the view for the administrator", "POST", f"v4.0.0/{here}/account-access/grant", grant, by=None)
        make(f"{when}: target view", "POST", f"v5.1.0/{here}/views/{view}/target-views", {
            "description": "näme", "metadata_view": "", "is_public": False, "which_alias_to_use": "private", "hide_metadata_if_alias_used": False,
            "name": f"_target_{when}", "allowed_permissions": ["can_see_transaction_amount", "can_see_bank_account_balance", "can_see_bank_account_currency"]})
        make(f"{when}: account through the view", "GET", f"v4.0.0/{here}/{view}/account")
        make(f"{when}: transactions through the view", "GET", f"v3.0.0/{here}/{view}/transactions")
        make(f"{when}: access for a DAuth user", "POST", f"v4.0.0/{here}/user-account-access",
             {"username": f"flow{when}", "provider": "dauth.ETHEREUM", "views": [{"view_id": view, "is_system": False}]}, by=None)
        terms = {"customer_id": made["customer 1"], "user_id": user, "counterparty_id": state["payee"], "date_signed": "2026-01-01T00:00:00Z",
                 "date_starts": "2026-01-01T00:00:00Z", "date_expires": "2099-01-01T00:00:00Z"}
        make(f"{when}: direct debit", "POST", f"v4.0.0/{here}/{view}/direct-debit", terms)
        make(f"{when}: standing order", "POST", f"v4.0.0/{here}/{view}/standing-order", {**terms, "amount": money("3"), "when": {"frequency": "YEARLY", "detail": "LAST_DAY"}})
        target = f"v5.1.0/{here}/views/{view}/target-views/_target_{when}"
        make(f"{when}: target view changed", "PUT", target, {"description": "changed", "metadata_view": "", "is_public": False, "which_alias_to_use": "public",
                                                            "hide_metadata_if_alias_used": True, "allowed_permissions": ["can_see_transaction_amount"]})
        make(f"{when}: target view read", "GET", target)
        make(f"{when}: target view deleted", "DELETE", target)
        make(f"{when}: account label changed", "POST", f"v4.0.0/{here}", {"label": f"näme {when}"})
        make(f"{when}: access revoked", "POST", f"v4.0.0/{here}/account-access/revoke", grant, by=None)
        make(f"{when}: account through the view after that", "GET", f"v4.0.0/{here}/{view}/account")
        # A grant from before access was kept per application has no consumer. A later grant of the same
        # view makes a second row, and access ends when both are revoked.
        make(f"{when}: access granted without a consumer", "POST", f"v4.0.0/{here}/account-access/grant", grant, by=None)
        sql("UPDATE accountaccess SET consumer_id = NULL WHERE consumer_id = 'ALL_CONSUMERS' AND "
            f"view_id = '{view}' AND user_fk = (SELECT id FROM resourceuser WHERE userid_ = '{uuid.UUID(state['admin_user_id'])}')")
        make(f"{when}: access granted once more", "POST", f"v4.0.0/{here}/account-access/grant", grant, by=None)
        for turn in ("first", "second"):
            make(f"{when}: access revoked for the {turn} time", "POST", f"v4.0.0/{here}/account-access/revoke", grant, by=None)
        make(f"{when}: account through the view after both", "GET", f"v4.0.0/{here}/{view}/account")

        # A routing without a scheme is accepted. The next update changes it and the one after removes it.
        kept = {"scheme": "IBAN", "address": state["sandbox_ibans"][1]}
        for name, routings in (("added", [kept, {"scheme": None, "address": f"first-{when}"}]),
                               ("changed", [kept, {"scheme": None, "address": f"second-{when}"}]), ("removed", [kept])):
            make(f"{when}: routing without a scheme {name}", "PUT", f"v3.1.0/management/{bank}/accounts/{state['second_account']}",
                 {"label": "näme", "type": "CURRENT", "branch_id": "DERBY6", "account_routings": routings})

        definition, records = f"v7.0.0/management/{bank}/dynamic-entities/{made['entity']}", f"v7.0.0/{bank}/dynamic-entities/{entity}"
        make(f"{when}: record changed", "PUT", f"{records}/{made['record OPEN']}", {"name": "changed", "status": "OPEN", "number": 7})
        make(f"{when}: dynamic entity backed up", "POST", f"{definition}/backup")
        make(f"{when}: another record of the audited entity", "POST", records, {"name": "audited", "status": "OPEN", "number": 8})
        make(f"{when}: root of the audit chains sealed again", "POST", "v7.0.0/management/dynamic-entity-audit-chains/root/seal")
        for chain in (f"{definition}/audit-chain", "v7.0.0/management/dynamic-entity-audit-chains/root"):
            for part in ("", "/entries", "/check"):
                make(f"{when}: {'audit chain' if chain.startswith(definition) else 'root of the audit chains'}{part.replace('/', ', ')}", "GET", chain + part)
        make(f"{when}: webhook changed", "PUT", f"{definition}/web-hooks/{made['webhook']}", {
            "url": "https://receiver.example.com/changed", "events": ["UPDATED", "DELETED"], "is_active": False, "description": ""})
        make(f"{when}: webhook deleted", "DELETE", f"{definition}/web-hooks/{made['webhook']}")
        make(f"{when}: dynamic entity changed", "PUT", definition, {"entity_name": entity, "has_personal_entity": True, "schema": {
            "description": "changed", "required": ["name"], "properties": {
                "name": {"type": "string", "example": "James"}, "status": {"type": "string", "example": "OPEN"}, "number": {"type": "integer", "example": 1},
                "extra": {"type": "boolean", "example": True}}}})

        retention = f"v7.0.0/management/{bank}/retention"
        make(f"{when}: retention preview", "GET", f"{retention}-policies/{made['policy archive']}/preview")
        make(f"{when}: retention run approved by the requester", "PUT", f"{retention}-runs/{made['run']}/approval", {"decision": "approve", "comment": ""})
        make(f"{when}: retention run approved", "PUT", f"{retention}-runs/{made['run']}/approval", {"decision": "approve", "comment": "Checked."}, by=None)
        closed["run"] = made_id(make(f"{when}: retention run that deletes", "POST", f"{retention}-policies/{made['policy delete']}/runs", {"mode": "execute"}), "retention_run_id")
        for name, run in (("archives", made["run"]), ("deletes", closed["run"])):
            make(f"{when}: items of the run that {name}", "GET", f"{retention}-runs/{run}/items")
        make(f"{when}: retention archive", "GET", f"{retention}-archive")
        make(f"{when}: retention policy changed", "PUT", f"{retention}-policies/{made['policy archive']}", {"retain_days": 30, "requires_approval": False})
        make(f"{when}: retention hold ended", "DELETE", f"{retention}-holds/{made['hold']}")
        make(f"{when}: records after the runs", "GET", records)
        make(f"{when}: personal file read", "GET", f"v7.0.0/{bank}/files/{made['file']}")
        make(f"{when}: personal files", "GET", f"v7.0.0/{bank}/my/files")
        make(f"{when}: content of the personal file", "GET", f"v7.0.0/{bank}/files/{made['file']}/content")

        market = f"v7.0.0/{here}/views/owner/market"
        make(f"{when}: market trade", "GET", f"{market}/trades/{made['trade']}", by=None)
        make(f"{when}: market settlement", "POST", f"{market}/settlements", {"trade_id": made["trade"], "step": "step1"}, by=None)
        make(f"{when}: market order after the match", "GET", f"{market}/orders/{made['BUY order']}", by=None)
        make(f"{when}: market order withdrawn", "DELETE", f"{market}/orders/{made['BUY order']}", by=None)
        key = made_id(make(f"{when}: joining key", "PUT", f"v6.0.0/chat-rooms/{made['room']}/joining-key"), "joining_key")
        make(f"{when}: joined with the key", "POST", "v6.0.0/chat-room-participants", {"joining_key": key}, by=None)
        make(f"{when}: glossary item changed", "PUT", f"v7.0.0/api/glossary/Rehearsal%20{when}", {"description": "changed"})
        make(f"{when}: ABAC policy executed", "POST", f"v6.0.0/management/abac-policies/account-access/execute", {"authenticated_user_id": user, "bank_id": BANK})
        make(f"{when}: transaction attribute changed", "PUT", f"v4.0.0/{here}/transactions/{made['transaction']}/attributes/{made['transaction attribute']}",
             {"name": "RENT", "type": "STRING", "value": "2"})
        make(f"{when}: settlement account", "POST", f"v4.0.0/{bank}/settlement-accounts", {
            "user_id": user, "payment_system": f"FLOW{when}", "balance": money("0"), "label": "näme", "branch_id": "DERBY6",
            "account_routings": [{"scheme": f"FLOW_{when}", "address": when}]})

    def prepare():
        """What only the start has to do: certificates that both builds are given, and roles of the owner."""
        state["certificates"] = {when: certificate(when) for when in ("before", "after")}
        for role in ("CanApproveRetentionRun", "CanGetRetentionRuns"):
            make(f"role {role}", "POST", f"v6.0.0/users/{user}/entitlements", {"bank_id": BANK, "role_name": role})
        system = make("permissions of the owner view", "GET", "v5.0.0/system-views/owner")
        state["owner_permissions"] = system.get("allowed_actions") or [k for k, v in system.items() if k.startswith("can_") and v is True]

    return prepare, open_records, close_records


def flows(args):
    """Payments, consents and the other requests that only work one after the other, each step with the
    ids that the step before it answered. With --label start the steps that leave something open run on
    the older build. Both builds then close what was left open, and run every flow from its beginning."""
    with open(args.state) as f:
        state = json.load(f)
    base, admin, owner = args.base, state["admin_token"], state["owner"]
    token = login(base, state, owner["username"], owner["password"])
    answers, account = {}, f"/obp/v4.0.0/banks/{BANK}/accounts/{owner['account']}"
    amount = lambda value: {"currency": owner["currency"], "amount": value}
    # A consent's passcode is only sent to an address that is held for the user.
    address = call(base, "GET", "/obp/v6.0.0/users/current", token=token)[1]["email"]

    def step(name, method, path, body=None, by=None, headers=None):
        """Sends a request, records its answer and returns the body, or {} if it was refused.
        The owner sends it, unless by is the token of another user, or "" for no token."""
        status, body = call(base, method, path, body, token=token if by is None else by, headers=headers, timeout=90)
        kept = {k: v for k, v in body.items() if k != "duration_time"} if isinstance(body, dict) else body
        answers[name] = {"status": status, "body": ordered(normalised(kept))}
        print(f"FLOWS|{args.label}|{name}|{status}|{short(answers[name]['body'], 200)}")
        return body if 200 <= status < 300 and isinstance(body, (dict, list)) else {}

    def berlin(name, method, path, body=None):
        return step(name, method, "/berlin-group/v1.3" + path, body,
                    headers={"X-Request-ID": str(uuid.uuid4()), "PSU-IP-Address": "127.0.0.1", "TPP-Redirect-URI": "https://example.com/back"})

    counterparty = state.get("payee", "rehearsal-none")
    iban, other = state.get("sandbox_ibans", ("", ""))
    here = {"bank_id": BANK, "account_id": state["second_account"]}
    payments = {
        "SANDBOX_TAN": {"to": here}, "ACCOUNT": {"to": here}, "ACCOUNT_OTP": {"to": here}, "FREE_FORM": {},
        "COUNTERPARTY": {"to": {"counterparty_id": counterparty}, "charge_policy": "SHARED"},
        "SEPA": {"to": {"iban": other}, "charge_policy": "SHARED",
                 "reasons": [{"code": "410", "document_number": "2020/154", "amount": "100", "currency": owner["currency"], "description": "SEPA payment"}]},
        "SIMPLE": {"to": {"name": "John Smith Ltd.", "description": "Invoice", "other_bank_routing_scheme": "OBP", "other_bank_routing_address": BANK,
                          "other_account_routing_scheme": "OBP", "other_account_routing_address": state["second_account"],
                          "other_account_secondary_routing_scheme": "", "other_account_secondary_routing_address": "",
                          "other_branch_routing_scheme": "", "other_branch_routing_address": ""}, "charge_policy": "SHARED"},
        "HOLD": {},
    }

    def pay(when, kind, value):
        version = "v6.0.0" if kind == "HOLD" else "v4.0.0"
        path = f"{account}/owner/transaction-request-types/{kind}/transaction-requests".replace("v4.0.0", version)
        body = {**payments[kind], "value": amount(value), "description": f"{when} {kind} näme “x”"}
        made = step(f"{when}: {kind} payment of {value}", "POST", path, body)
        return {"id": made.get("id"), "challenge": (made.get("challenges") or [{}])[0].get("id")}

    def sql(*statements):
        container, database = args.database.split(":")
        subprocess.run(["docker", "exec", container, "psql", "-U", "postgres", "-d", database, "-qAt", "-v", "ON_ERROR_STOP=1",
                        *[part for statement in statements for part in ("-c", statement)]], check=True)

    def known_passcode(consent_id):
        """Makes 123 the passcode of a consent. The one it was made with is only sent by email or SMS,
        and the database holds no more than its hash."""
        sql("SET client_min_messages = warning", "CREATE EXTENSION IF NOT EXISTS pgcrypto",
            f"UPDATE mappedconsent SET mchallenge = substr(crypt('123', msalt), 1, 44) WHERE mconsentid = '{uuid.UUID(consent_id)}'")

    def answer(when, kind, made, passcode, value):
        path = f"{account}/owner/transaction-request-types/{kind}/transaction-requests/{made['id']}/challenge"
        step(f"{when}: {kind} payment of {value} answered with {passcode}", "POST", path, {"id": made["challenge"], "answer": passcode})

    def begin(when):
        """What is left open: payments, consents and requests that wait for an answer."""
        made = {f"payments of {value}": {kind: pay(when, kind, value) for kind in payments if kind != "HOLD"} for value in ("2000", "1900")}
        view = {"bank_id": BANK, "account_id": owner["account"], "view_id": "owner"}
        consent_body = {"everything": False, "views": [view], "entitlements": [], "time_to_live": 3600}
        for method, extra in (("IMPLICIT", {}), ("EMAIL", {"email": address})):
            made[f"consent {method}"] = step(f"{when}: {method} consent", "POST", f"/obp/v5.1.0/my/consents/{method}", {**consent_body, **extra})
            made[f"old consent {method}"] = step(f"{when}: {method} consent, v3.1.0", "POST", f"/obp/v3.1.0/banks/{BANK}/my/consents/{method}", {**consent_body, **extra})
        made["consent request"] = step(f"{when}: consent request", "POST", "/obp/v5.0.0/consumer/consent-requests", {
            "everything": False, "account_access": [{"account_routing": {"scheme": "IBAN", "address": iban}, "view_id": "owner"}],
            "email": address, "time_to_live": 3600})
        until = time.strftime("%Y-%m-%d", time.gmtime(time.time() + 30 * 86400))
        routed = lambda address: {"bank_routing": {"scheme": "OBP", "address": BANK}, "account_routing": {"scheme": "IBAN", "address": address},
                                  "branch_routing": {"scheme": "", "address": ""}}
        limit = {"currency": owner["currency"], "max_single_amount": "1000.11", "max_monthly_amount": "10000.11", "max_number_of_monthly_transactions": 10,
                 "max_yearly_amount": "12000.11", "max_number_of_yearly_transactions": 100, "max_total_amount": "10000.12", "max_number_of_transactions": 100}
        made["vrp request"] = step(f"{when}: VRP consent request", "POST", "/obp/v5.1.0/consumer/vrp-consent-requests", {
            "from_account": routed(iban), "to_account": {**routed(other), "counterparty_name": f"{when} payee", "limit": limit},
            "email": address, "time_to_live": 3600})
        for version, path, risk in (("v3.1", "/open-banking/v3.1", ""), ("v4.0.1", "/open-banking/v4.0.1/aisp", {})):
            made[f"uk {version}"] = step(f"{when}: UK {version} consent", "POST", f"{path}/account-access-consents", {
                "Data": {"Permissions": ["ReadAccountsBasic", "ReadBalances", "ReadTransactionsBasic", "ReadTransactionsDebits"],
                         "ExpirationDateTime": f"{until}T10:00:00.000Z", "TransactionFromDateTime": "2020-01-01T00:00:00.000Z",
                         "TransactionToDateTime": f"{until}T10:00:00.000Z"}, "Risk": risk})
        made["berlin consent"] = berlin(f"{when}: Berlin Group consent", "POST", "/consents", {
            "access": {"accounts": [{"iban": iban}], "balances": [{"iban": iban}], "transactions": [{"iban": iban}]},
            "recurringIndicator": True, "validUntil": until, "frequencyPerDay": 4, "combinedServiceIndicator": False})
        for name, value in (("small", "12"), ("large", "2000"), ("wrong", "2050"), ("cancelled", "2100"), ("completed", "500"), ("basket", "2200")):
            made[f"berlin {name}"] = berlin(f"{when}: Berlin Group {name} payment", "POST", "/payments/sepa-credit-transfers", {
                "debtorAccount": {"iban": iban}, "instructedAmount": {"currency": "EUR", "amount": value},
                "creditorAccount": {"iban": other}, "creditorName": "Merchant"})
        made["berlin periodic"] = berlin(f"{when}: Berlin Group periodic payment", "POST", "/periodic-payments/sepa-credit-transfers", {
            "debtorAccount": {"iban": iban}, "instructedAmount": {"currency": "EUR", "amount": "15"}, "creditorAccount": {"iban": other},
            "creditorName": "Merchant", "startDate": until, "frequency": "Monthly", "dayOfExecution": "01"})
        made["berlin basket set"] = berlin(f"{when}: Berlin Group signing basket", "POST", "/signing-baskets",
                                           {"paymentIds": [made["berlin basket"].get("paymentId", "rehearsal-none")]})
        made["access request"] = step(f"{when}: account access request", "POST", f"{account}/account-access-requests".replace("v4.0.0", "v6.0.0"), {
            "target_user_id": state["admin_user_id"], "view_id": "auditor" if when == "before" else "accountant", "is_system_view": True, "business_justification": "Rehearsal."}, by=admin)
        room = made["room"] = step(f"{when}: chat room", "POST", f"/obp/v6.0.0/banks/{BANK}/chat-rooms", {"name": f"{when} room", "description": "näme"}, by=admin)
        made["message"] = step(f"{when}: chat message", "POST", f"/obp/v6.0.0/banks/{BANK}/chat-rooms/{room.get('chat_room_id')}/messages",
                               {"content": "hello “x” 中文", "message_type": "text"}, by=admin)
        return made

    def with_jwt(consent):
        return {"Consent-JWT": consent.get("jwt", "none"), "Consumer-Key": state["consumer_key"]}

    def finish(when, made):
        for value, passcodes in (("2000", ("123",)), ("1900", ("999", "123"))):
            for kind, payment in made[f"payments of {value}"].items():
                for passcode in passcodes:
                    answer(when, kind, payment, passcode, value)
                step(f"{when}: {kind} payment of {value} read", "GET", f"/obp/v4.0.0/banks/{BANK}/accounts/{owner['account']}/owner/transaction-requests/{payment['id']}")
        for name in [n for n in made if "consent IMPLICIT" in n or "consent EMAIL" in n]:
            consent_id = made[name].get("consent_id")
            known_passcode(consent_id)
            for passcode in ("123",) if "IMPLICIT" in name else ("999", "123"):
                step(f"{when}: {name} answered with {passcode}", "POST", f"/obp/v3.1.0/banks/{BANK}/consents/{consent_id}/challenge", {"answer": passcode})
            step(f"{when}: {name} used", "GET", f"{account}/owner/account", by="", headers=with_jwt(made[name]))
            step(f"{when}: {name} read", "GET", f"/obp/v5.1.0/user/current/consents/{consent_id}")
            step(f"{when}: {name} revoked", "DELETE", f"/obp/v5.1.0/my/consents/{consent_id}")
            step(f"{when}: {name} used after it was revoked", "GET", f"{account}/owner/account", by="", headers=with_jwt(made[name]))
        request = made["consent request"].get("consent_request_id")
        step(f"{when}: consent request read", "GET", f"/obp/v5.0.0/consumer/consent-requests/{request}")
        granted = step(f"{when}: consent from the request", "POST", f"/obp/v5.0.0/consumer/consent-requests/{request}/IMPLICIT/consents", {})
        known_passcode(granted["consent_id"])
        step(f"{when}: consent from the request answered", "POST", f"/obp/v3.1.0/banks/{BANK}/consents/{granted.get('consent_id')}/challenge", {"answer": "123"})
        step(f"{when}: consent from the request used", "GET", f"{account}/owner/account", by="", headers=with_jwt(granted))

        request = made["vrp request"].get("consent_request_id")
        granted = step(f"{when}: VRP consent", "POST", f"/obp/v5.0.0/consumer/consent-requests/{request}/IMPLICIT/consents", {})
        known_passcode(granted["consent_id"])
        step(f"{when}: VRP consent answered", "POST", f"/obp/v3.1.0/banks/{BANK}/consents/{granted.get('consent_id')}/challenge", {"answer": "123"})
        step(f"{when}: VRP consent used", "GET", "/obp/v4.0.0/my/accounts", by="", headers=with_jwt(granted))
        for version, path in (("v3.1", "/open-banking/v3.1"), ("v4.0.1", "/open-banking/v4.0.1/aisp")):
            data = made[f"uk {version}"].get("Data") or {}
            for method in ("GET", "DELETE", "GET"):
                step(f"{when}: UK {version} consent {method}" + (" again" if f"{when}: UK {version} consent {method}" in answers else ""),
                     method, f"{path}/account-access-consents/{data.get('ConsentId')}")

        def authorise(name, path, passcodes=("123",)):
            started = berlin(f"{when}: {name} authorisation", "POST", f"{path}/authorisations", {"scaAuthenticationData": ""})
            authorisation = started.get("authorisationId", "rehearsal-none")
            for passcode in passcodes:
                berlin(f"{when}: {name} authorised with {passcode}", "PUT", f"{path}/authorisations/{authorisation}", {"scaAuthenticationData": passcode})
            berlin(f"{when}: {name} authorisation status", "GET", f"{path}/authorisations/{authorisation}")
            berlin(f"{when}: {name} status", "GET", f"{path}/status")
            berlin(f"{when}: {name} read", "GET", path)

        paths = "/payments/sepa-credit-transfers/"
        authorise("Berlin Group consent", f"/consents/{made['berlin consent'].get('consentId')}")
        authorise("Berlin Group large payment", paths + str(made["berlin large"].get("paymentId")))
        authorise("Berlin Group payment with a wrong passcode", paths + str(made["berlin wrong"].get("paymentId")), ("999", "123"))
        authorise("Berlin Group signing basket", f"/signing-baskets/{made['berlin basket set'].get('basketId')}")
        for name in ("cancelled", "completed"):
            path = paths + str(made[f"berlin {name}"].get("paymentId"))
            berlin(f"{when}: Berlin Group {name} payment, cancellation", "DELETE", path)
            started = berlin(f"{when}: Berlin Group {name} payment, cancellation authorisation", "POST", f"{path}/cancellation-authorisations", {"scaAuthenticationData": ""})
            authorisation = started.get("authorisationId") or started.get("cancellationId")
            berlin(f"{when}: Berlin Group {name} payment, cancellation authorised", "PUT", f"{path}/cancellation-authorisations/{authorisation}", {"scaAuthenticationData": "123"})
            berlin(f"{when}: Berlin Group {name} payment, cancellation status", "GET", f"{path}/cancellation-authorisations/{authorisation}")
            berlin(f"{when}: Berlin Group {name} payment, status after the cancellation", "GET", f"{path}/status")
        berlin(f"{when}: Berlin Group small payment status", "GET", paths + str(made["berlin small"].get("paymentId")) + "/status")
        with_consent = {"Consent-ID": str(made["berlin consent"].get("consentId")), "X-Request-ID": str(uuid.uuid4()), "PSU-IP-Address": "127.0.0.1",
                        "Consumer-Key": state["consumer_key"]}
        step(f"{when}: Berlin Group accounts with the consent", "GET", "/berlin-group/v1.3/accounts?withBalance=true", by="", headers=with_consent)
        berlin(f"{when}: Berlin Group consent deleted", "DELETE", f"/consents/{made['berlin consent'].get('consentId')}")
        berlin(f"{when}: Berlin Group consent status after it was deleted", "GET", f"/consents/{made['berlin consent'].get('consentId')}/status")

        request = f"{account}/account-access-requests/{made['access request'].get('account_access_request_id')}".replace("v4.0.0", "v6.0.0")
        step(f"{when}: account access request approved", "POST", f"{request}/approval", {"comment": "Approved."})
        step(f"{when}: account access request rejected after that", "POST", f"{request}/rejection", {"comment": "Rejected."})
        room = f"/obp/v6.0.0/banks/{BANK}/chat-rooms/{made['room'].get('chat_room_id')}"
        message = f"{room}/messages/{made['message'].get('chat_message_id')}"
        step(f"{when}: chat message changed", "PUT", message, {"content": "changed"}, by=admin)
        step(f"{when}: chat thread", "POST", f"{message}/thread", {"content": "reply", "message_type": "text"}, by=admin)
        step(f"{when}: chat reaction", "POST", f"{message}/reactions", {"emoji": "thumbsup"}, by=admin)
        step(f"{when}: chat participant", "POST", f"{room}/participants", {"user_id": state["owner_user_id"], "permissions": ["can_delete_message"]}, by=admin)
        step(f"{when}: chat messages read", "GET", f"{room}/messages", by=admin)
        step(f"{when}: chat messages read by the participant", "GET", f"{room}/messages")

    if args.label == "start":
        me = step("owner", "GET", "/obp/v6.0.0/users/current")
        state["owner_user_id"], state["owner_provider"] = me["user_id"], me["provider"]
        with open(args.sandbox) as f:
            by_id = {a["id"]: a["IBAN"] for a in json.load(f)["accounts"] if a["bank"] == BANK}
        state["sandbox_ibans"] = [by_id[owner["account"]], by_id[state["second_account"]]]
        for view in ("ReadAccountsBerlinGroup", "ReadBalancesBerlinGroup", "ReadTransactionsBerlinGroup", "InitiatePaymentsBerlinGroup"):
            step(f"view {view}", "POST", f"{account}/account-access/grant", {"user_id": me["user_id"], "view": {"view_id": view, "is_system": True}})
        for role in ("CanCreateAnyTransactionRequest", "CanUpdateAccountAccessRequestAtOneBank"):
            step(f"role {role}", "POST", f"/obp/v6.0.0/users/{me['user_id']}/entitlements", {"bank_id": BANK, "role_name": role}, by=admin)
        payee = step("counterparty of the owner", "POST", f"{account}/owner/counterparties", {
            "name": "rehearsal payee", "description": "Rent", "currency": owner["currency"], "is_beneficiary": True, "bespoke": [],
            "other_account_routing_scheme": "OBP", "other_account_routing_address": state["second_account"],
            "other_account_secondary_routing_scheme": "IBAN", "other_account_secondary_routing_address": state["sandbox_ibans"][1],
            "other_bank_routing_scheme": "OBP", "other_bank_routing_address": BANK, "other_branch_routing_scheme": "", "other_branch_routing_address": ""})
        state["payee"] = counterparty = payee.get("counterparty_id", "rehearsal-none")
        iban, other = state["sandbox_ibans"]
        payments["COUNTERPARTY"]["to"], payments["SEPA"]["to"] = {"counterparty_id": counterparty}, {"iban": other}
        state["open"] = begin("before")
        prepare, open_records, _ = record_flows(step, state, base, admin, sql)
        prepare()
        state["open records"] = open_records("before")
        with open(args.state, "w") as f:
            json.dump(state, f)
    else:
        finish("before", state["open"])
        for kind in payments:
            pay("after", kind, "10")
        finish("after", begin("after"))
        _, open_records, close_records = record_flows(step, state, base, admin, sql)
        close_records("before", state["open records"])
        close_records("after", open_records("after"))
        step("balance of the owner", "GET", f"/obp/v6.0.0/my/banks/{BANK}/accounts/{owner['account']}/account")
        step("transactions of the owner", "GET", f"/obp/v6.0.0/my/banks/{BANK}/accounts/{owner['account']}/transactions")
        step("transaction requests of the owner", "GET", f"/obp/v5.1.0/banks/{BANK}/accounts/{owner['account']}/owner/transaction-requests")
        step("consents of the owner", "GET", "/obp/v5.1.0/my/consents")
        step("consents of everyone", "GET", "/obp/v5.1.0/management/consents?limit=200", by=admin)
        step("consents of the bank", "GET", f"/obp/v5.1.0/management/consents/banks/{BANK}?limit=200", by=admin)
    worked = sum(1 for a in answers.values() if 200 <= a["status"] < 300)
    print(f"FLOWS|{args.label}|{worked} of {len(answers)} steps succeeded, {sum(1 for a in answers.values() if a['status'] >= 500 or a['status'] == 0)} server errors")
    with open(args.out, "w") as f:
        json.dump(answers, f, indent=1, sort_keys=True)


def ordered(value):
    """value with every list in one order, so that lists are compared by their content."""
    if isinstance(value, dict):
        return {k: ordered(v) for k, v in value.items()}
    if isinstance(value, list):
        return sorted((ordered(v) for v in value), key=lambda v: json.dumps(v, sort_keys=True))
    return value


def places(value, path=()):
    """The paths of all fields below value. Of a list only the first element is looked into."""
    items = value.items() if isinstance(value, dict) else [(0, value[0])] if isinstance(value, list) and value else []
    for key, child in items:
        yield path + (key,), child
        yield from places(child, path + (key,))


def changed(value, path, new):
    """A copy of value with the field at path replaced by new, or removed if new is REMOVED."""
    copy = dict(value) if isinstance(value, dict) else list(value)
    key = path[0]
    if len(path) > 1:
        copy[key] = changed(copy[key], path[1:], new)
    elif new is REMOVED:
        del copy[key]
    else:
        copy[key] = new
    return copy


REMOVED = object()


def other_values(value):
    """Values a bank could send in place of value, each with a name."""
    yield "removed", REMOVED
    yield "null", None
    if isinstance(value, bool):
        yield "text", "true" if value else "false"
        yield "number", 1
    elif isinstance(value, (int, float)):
        yield "text", str(value)
        yield "fraction", 1.5
        yield "large", 12345678901234567890
    elif isinstance(value, str):
        yield "number", 12345
        yield "empty", ""
        if re.match(r"\d{4}-\d\d-\d\d", value):
            yield "day only", value[:10]
            yield "with offset", value[:10] + "T10:20:30+0100"
            yield "with millis", value[:10] + "T10:20:30.123Z"
        else:
            yield "unicode", "\u201cÄ中\u201d \U0001F600"
    elif isinstance(value, dict):
        yield "text", "text"
        yield "empty", {}
        yield "extra field", {**value, "rehearsalExtra": {"a": [1]}}
    elif isinstance(value, list):
        yield "empty", []
        yield "object", value[0] if value else {}
        yield "twice", value + value
        yield "with null", value + [None]


def bank_replies(example):
    """(name, HTTP status, body) for the example reply of the message docs and for changed forms of it."""
    yield "as documented", 200, json.dumps(example)
    if not isinstance(example, dict):
        return
    for path, value in places(example):
        name = ".".join("0" if isinstance(k, int) else k for k in path)
        for kind, new in other_values(value):
            yield f"{name} {kind}", 200, json.dumps(changed(example, path, new))
    yield "extra field", 200, json.dumps({**example, "rehearsalExtra": 1})
    yield "not JSON", 200, "no JSON here"
    yield "empty body", 200, ""
    yield "empty object", 200, "{}"
    for status in (400, 404, 500):
        yield f"HTTP {status}", status, json.dumps({"code": status, "message": "rehearsal says no"})
        yield f"HTTP {status} not JSON", status, "no JSON here"


def settled(value, today):
    """value without what a build makes up itself: ids and the date of today."""
    if isinstance(value, dict):
        return {k: "<made up>" if re.search(r"correlation_?id|session_?id|request_?id|token|jwt|challenge|secret", k, re.I)
                else settled(v, today) for k, v in value.items()}
    if isinstance(value, list):
        return [settled(v, today) for v in value]
    if isinstance(value, str):
        value = re.sub(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<uuid>", value)
        value = re.sub(rf"({today})(T[0-9:.]+(Z|[+-]\d{{4}})?)?", "<now>", value)
    return value


def amqp_bank(port, reply, received):
    """A bank's Adapter on RabbitMQ: records each request and answers it with the current reply.
    Returns a function that stops it."""
    import pika
    ready, stop = threading.Event(), []

    def serve():
        connection = pika.BlockingConnection(pika.ConnectionParameters("127.0.0.1", port, heartbeat=0))
        channel = connection.channel()
        channel.queue_declare("obp_rpc_queue", durable=True, arguments={"x-message-ttl": 60000})
        channel.queue_purge("obp_rpc_queue")

        def answer(ch, method, properties, body):
            received.append(body.decode("utf-8", "replace"))
            ch.basic_publish("", properties.reply_to, reply[1].encode(),
                             pika.BasicProperties(correlation_id=properties.correlation_id, content_type="application/json"))

        channel.basic_consume("obp_rpc_queue", answer, auto_ack=True)
        stop.append(lambda: connection.add_callback_threadsafe(channel.stop_consuming))
        ready.set()
        channel.start_consuming()
        connection.close()

    thread = threading.Thread(target=serve, daemon=True)
    thread.start()
    if not ready.wait(60):
        raise RuntimeError("no connection to RabbitMQ")
    return lambda: (stop[0](), thread.join(30))


def connector_replies(args):
    """Routes one connector method at a time to a bank of our own and records what the API answers
    when that bank replies with the documented example, and with changed forms of it. The older
    build writes the examples it documents to a file, so that both builds get the same replies.
    With --broker the bank is an Adapter on RabbitMQ and the connector is the RabbitMQ one; then the
    message each method sends for the documented example is recorded in --messages."""
    with open(args.state) as f:
        state = json.load(f)
    admin, owner = state["admin_token"], state["owner"]
    reply, received = [200, "{}"], []

    class Bank(http.server.BaseHTTPRequestHandler):
        def do_POST(self):
            self.rfile.read(int(self.headers.get("Content-Length") or 0))
            received.append(self.path)
            answer = reply[1].encode()
            self.send_response(reply[0])
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(answer)))
            self.end_headers()
            self.wfile.write(answer)

        do_GET = do_PUT = do_DELETE = do_POST

        def log_message(self, *ignored):
            pass

    if args.broker:
        connector_name, stop_bank = "rabbitmq_vOct2024", amqp_bank(int(args.broker), reply, received)
    else:
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Bank)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        connector_name, stop_bank = "rest_vMar2019", server.shutdown

    if args.label == "from":
        status, docs = call(args.base, "GET", f"/obp/v6.0.0/message-docs/{connector_name}", token=admin, timeout=600)
        if status != 200:
            raise RuntimeError(f"message docs answered {status}: {short(docs, 600)}")
        examples = {d["process"].split(".")[-1]: d["example_inbound_message"] for d in docs["message_docs"]}
        with open(args.examples, "w") as f:
            json.dump(examples, f)
    else:
        with open(args.examples) as f:
            examples = json.load(f)

    today = "|".join(time.strftime("%Y-%m-%d", time.gmtime(time.time() + d)) for d in (-86400, 0, 86400))
    battery = connector_battery(state)
    answers, messages, routed, seen = {}, {}, 0, set()
    for method, example in sorted(examples.items()):
        status, routing = call(args.base, "POST", "/obp/v3.1.0/management/method_routings", {
            "method_name": method, "connector_name": connector_name, "is_bank_id_exact_match": False, "bank_id_pattern": ".*",
            "parameters": [] if args.broker else [{"key": "url", "value": f"http://127.0.0.1:{server.server_port}/{method}"}]},
            admin)
        if status != 201:
            print(f"SKIPPED|route {method}|{status} {short(routing, 200)}")
            continue
        routed += 1
        for verb, path, body, token in battery:
            for name, http_status, text in bank_replies(example):
                reply[:] = [http_status, text]
                del received[:]
                status, answer = call(args.base, verb, path, body, token, timeout=60)
                # Only the routed method goes to RabbitMQ; over HTTP its name is in the path.
                used = received if args.broker else [p for p in received if p.startswith(f"/{method}")]
                if not used:
                    break  # this request does not use the method
                seen.add(method)
                if args.broker and name == "as documented":
                    sent = f"{method} <- {verb} {path.replace(owner['account'], 'ACCOUNT')}"
                    messages[sent] = normalised(json.loads(used[0]))
                key = f"{method}|{name}|{verb} {path.replace(owner['account'], 'ACCOUNT')}"
                answers[key] = {"status": status, "body": settled(answer, today), "reply": short(text, 300)}
        status, body = call(args.base, "DELETE", f"/obp/v3.1.0/management/method_routings/{routing['method_routing_id']}", token=admin)
        if status not in (200, 204):
            raise RuntimeError(f"routing of {method} could not be removed: {status} {short(body)}")
    stop_bank()
    with open(args.out, "w") as f:
        json.dump(answers, f, indent=1, sort_keys=True)
    if args.messages:
        with open(args.messages, "w") as f:
            json.dump(messages, f, indent=1, sort_keys=True)
    statuses = {}
    for a in answers.values():
        statuses[a["status"]] = statuses.get(a["status"], 0) + 1
    print(f"REPLIES|{args.label}|{routed} of {len(examples)} methods routed, {len(seen)} used, "
          f"{len(answers)} answers, by status {dict(sorted(statuses.items()))}")


def error_code(body):
    message = body.get("message") if isinstance(body, dict) else None
    found = re.match(r"OBP-\d+", message or "")
    return found.group(0) if found else None


def compare_replies(args):
    with open(args.first) as f:
        first = json.load(f)
    with open(args.new) as f:
        new = json.load(f)
    lines, groups, wording = [], {}, 0
    for key in sorted(set(first) | set(new)):
        method, name, request = key.split("|", 2)
        a, b = first.get(key), new.get(key)
        if a is None or b is None:
            kind, what = "REPLYCALL", "only the older build called the bank" if b is None else "only the newer build called the bank"
        elif a["status"] != b["status"]:
            kind, what = "REPLYSTATUS", f"{a['status']} -> {b['status']}"
        elif a["body"] == b["body"]:
            continue
        elif 200 <= a["status"] < 300:
            found = [f"{path} {sort}: {short(x, 60)} -> {short(y, 60)}" for path, sort, x, y in differences(a["body"], b["body"])]
            kind, what = "REPLYBODY", short("; ".join(found), 300)
        elif error_code(a["body"]) != error_code(b["body"]):
            kind, what = "REPLYERROR", f"{a['status']}: {error_code(a['body'])} -> {error_code(b['body'])}"
        else:
            wording += 1
            continue
        lines.append(f"{kind}|{key}|{what}|reply {(a or b)['reply']}|from {short((a or {}).get('body'), 500)}|to {short((b or {}).get('body'), 500)}")
        groups.setdefault((kind, method, name, what), []).append(request)
    summary = [f"{kind}|{method}|{name}|{what}|{len(requests)} requests, one is {requests[0]}"
               for (kind, method, name, what), requests in sorted(groups.items())]
    summary.append(f"REPLYCOMPARE|{len(set(first) | set(new))} answers, {len(lines)} differ, {len(groups)} kinds of difference, "
                   f"{wording} more differ only in the wording of an error")
    with open(args.out, "w") as f:
        f.write("\n".join(summary) + "\n\n" + "\n".join(lines) + "\n")
    print("\n".join(summary[-60:]))


# Writes that would spoil the requests sent after them: they lock or limit the caller, reroute the
# connector, add validations to other endpoints or take access away.
NOT_WRITTEN = re.compile(r"lock|password|/logout|/my/logins|method_routing|connector-method|authentication-type-validation|"
                         r"json-schema-validation|rate-limit|call-limit|management/consumers|/cache|migrat|cascade|sandbox/data-import|"
                         r"log-level|revoke|refresh|deactivate|disable|stream|/signal/|/sse", re.I)

# Deletions that would take the caller or what every other request needs away.
NOT_DELETED = re.compile(r"/users/[A-Z_]+$|/users/provider/|entitlement|views|/banks/BANK_ID$|/banks/[A-Z_]*BANK_ID$|"
                         r"/accounts/ACCOUNT_ID$", re.I)


def webhooks(args):
    """Registers webhooks on the older build, changes data, and records what the webhooks receive. The
    newer build is not told about them again: it has to send from what the older one stored."""
    with open(args.state) as f:
        state = json.load(f)
    admin = login(args.base, state, ADMIN, state["admin_password"])
    owner = login(args.base, state, state["owner"]["username"], state["owner"]["password"])
    account, port = state["owner"]["account"], int(args.port)
    received = []

    class Capture(http.server.BaseHTTPRequestHandler):
        def do_POST(self):
            raw = self.rfile.read(int(self.headers.get("Content-Length") or 0)).decode("utf-8", "replace")
            headers = sorted(h.lower() for h in self.headers.keys() if h.lower().startswith(("obp-", "content-type", "authorization")))
            received.append((self.command, self.path, headers, raw))
            self.send_response(200)
            self.send_header("Content-Length", "0")
            self.end_headers()

        do_PUT = do_POST

        def log_message(self, *ignored):
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", port), Capture)
    threading.Thread(target=server.serve_forever, daemon=True).start()

    def step(name, method, path, body=None, token=admin, *accepted):
        status, reply = call(args.base, method, path, body, token)
        if status not in (accepted or (200, 201, 204)):
            print(f"WEBHOOK|{args.label}|{name} answered {status}|{short(reply)}")
            return None
        return reply or {}

    spaces = [(BANK, f"/obp/v6.0.0/management/banks/{BANK}/dynamic-entities", "rehearsal_bank",
               f"/obp/dynamic-entity/banks/{BANK}/rehearsal_bank"),
              (SYSTEM_SPACE, "/obp/v6.0.0/management/system-dynamic-entities", "rehearsal_system",
               "/obp/dynamic-entity/rehearsal_system")]
    if args.label == "from":
        target = f"http://127.0.0.1:{port}"
        http_post = {"http_method": "POST", "http_protocol": "HTTP/1.1"}
        for role in ("CanCreateWebhook", "CanCreateSystemAccountNotificationWebhook",
                     "CanCreateAccountNotificationWebhookAtOneBank", "CanCreateDynamicEntityWebhook"):
            for bank in (BANK, SYSTEM_SPACE, ""):
                call(args.base, "POST", f"/obp/v6.0.0/users/{state['admin_user_id']}/entitlements",
                     {"bank_id": bank, "role_name": role}, admin)
        for trigger in ("OnBalanceChange", "OnCreditTransaction", "OnDebitTransaction"):
            step(f"account webhook {trigger}", "POST", f"/obp/v3.1.0/banks/{BANK}/account-web-hooks",
                 {"account_id": account, "trigger_name": trigger, "url": f"{target}/account/{trigger}",
                  "is_active": "true", **http_post})
        step("system notification webhook", "POST", "/obp/v4.0.0/web-hooks/account/notifications/on-create-transaction",
             {"url": f"{target}/system-notification", **http_post})
        step("bank notification webhook", "POST",
             f"/obp/v4.0.0/banks/{BANK}/web-hooks/account/notifications/on-create-transaction",
             {"url": f"{target}/bank-notification", **http_post})
        for space, management, entity, _ in spaces:
            listed = step("list dynamic entities", "GET", management) or {}
            ids = [e.get("dynamic_entity_id") for e in listed.get("dynamic_entities", []) if entity in json.dumps(e)]
            if ids:
                step(f"dynamic entity webhook {entity}", "POST",
                     f"/obp/v7.0.0/management/banks/{space}/dynamic-entities/{ids[0]}/web-hooks",
                     {"url": f"{target}/dynamic-entity/{entity}", "events": ["CREATED", "UPDATED", "DELETED"]})
            else:
                print(f"WEBHOOK|{args.label}|no dynamic entity {entity}|{short(listed)}")

    step("transaction", "POST", f"/obp/v6.0.0/banks/{BANK}/accounts/{account}/owner/transaction-request-types/SANDBOX_TAN/transaction-requests",
         {"to": {"bank_id": state["target"]["bank"], "account_id": state["target"]["account"]},
          "value": {"currency": state["owner"]["currency"], "amount": "0.01"}, "description": "webhooks"}, owner)
    for _, _, entity, records in spaces:
        record = step(f"create {entity}", "POST", records, {"name": "webhook", "number": 1}) or {}
        record_id = record.get(entity, {}).get(f"{entity}_id")
        if record_id:
            step(f"update {entity}", "PUT", f"{records}/{record_id}", {"name": "webhook changed", "number": 2})
            step(f"delete {entity}", "DELETE", f"{records}/{record_id}")

    started, seen, quiet = time.time(), 0, time.time()
    while time.time() - started < 180 and time.time() - quiet < 30:
        time.sleep(2)
        if len(received) != seen:
            seen, quiet = len(received), time.time()
    server.shutdown()

    found = {}
    for method, path, headers, raw in received:
        try:
            body = json.loads(raw)
        except ValueError:
            body = raw
        event = str(body.get("event_name") or body.get("event") or "") if isinstance(body, dict) else ""
        found[f"{method} {path} {event}".strip()] = {"headers": headers, "body": normalised(body)}
    for name, value in sorted(found.items()):
        print(f"WEBHOOK|{args.label}|{name}|{short(value, 400)}")
    print(f"WEBHOOK|{args.label}|{len(received)} requests received, {len(found)} kinds")
    with open(args.out, "w") as f:
        json.dump(found, f, indent=1, sort_keys=True)


def grpc_stubs(proto_dir):
    """Compiles the .proto files of the repository into Python modules, in a directory of its own."""
    from grpc_tools import protoc
    out = tempfile.mkdtemp()
    names = ["api", "chat", "signal", "log_cache", "metrics_stream"]
    if protoc.main(["protoc", f"-I{proto_dir}", f"--python_out={out}", f"--grpc_python_out={out}"]
                   + [f"{proto_dir}/{name}.proto" for name in names]) != 0:
        raise RuntimeError("protoc could not compile the .proto files")
    sys.path.insert(0, out)
    return {name: (importlib.import_module(f"{name}_pb2"), importlib.import_module(f"{name}_pb2_grpc")) for name in names}


def grpc_calls(args):
    """Calls every gRPC service of one build and records what it answers or pushes."""
    stubs = grpc_stubs(args.protos)
    import grpc
    from google.protobuf import empty_pb2, json_format
    from grpc_reflection.v1alpha import reflection_pb2, reflection_pb2_grpc

    (api, api_rpc), (chat, chat_rpc), (signal, signal_rpc), (logs, logs_rpc), (metrics, metrics_rpc) = stubs.values()
    with open(args.state) as f:
        state = json.load(f)
    admin = login(args.base, state, ADMIN, state["admin_password"])
    owner = login(args.base, state, state["owner"]["username"], state["owner"]["password"])
    channel = grpc.insecure_channel(args.target)
    grpc.channel_ready_future(channel).result(timeout=60)
    found = {}

    def auth(token):
        return (("authorization", f"DirectLogin token={token}"),)

    def plain(message):
        return json_format.MessageToDict(message, preserving_proto_field_name=True)

    def record(name, value):
        found[name] = normalised(value)
        print(f"GRPC|{args.label}|{name}|{short(found[name], 300)}")

    def answer(name, function):
        try:
            record(name, function())
        except grpc.RpcError as e:
            record(name, {"status": e.code().name, "details": e.details()})
        except Exception as e:  # a failed set-up call is a result too, not the end of the run
            record(name, {"error": f"{type(e).__name__}: {e}"})

    def listen(name, stream, trigger=lambda: None):
        """The first message a server stream pushes after trigger has run."""
        events = queue.Queue()

        def read():
            try:
                for message in stream:
                    events.put(plain(message))
                    return
                events.put({"status": "the stream ended without a message"})
            except grpc.RpcError as e:
                events.put({"status": e.code().name, "details": e.details()})

        threading.Thread(target=read, daemon=True).start()
        time.sleep(3)
        try:
            trigger()
            record(name, events.get(timeout=30))
        except queue.Empty:
            record(name, {"status": "no message within 30 s"})
        except Exception as e:
            record(name, {"error": f"{type(e).__name__}: {e}"})
        stream.cancel()

    def services():
        stub = reflection_pb2_grpc.ServerReflectionStub(channel)
        replies = stub.ServerReflectionInfo(iter([reflection_pb2.ServerReflectionRequest(list_services="")]), timeout=30)  # NOSONAR a generated gRPC method
        return sorted(s.name for reply in replies for s in reply.list_services_response.service)

    answer("reflection services", services)

    banks = api_rpc.ObpServiceStub(channel)
    for name, metadata in [("admin", auth(admin)), ("no authorization", ()), ("wrong token", auth("not-a-token"))]:
        answer(f"getBanks, {name}", lambda: plain(banks.getBanks(empty_pb2.Empty(), metadata=metadata, timeout=60)))

    def rest(method, path, body, token, *accepted):
        status, reply = call(args.base, method, path, body, token)
        if status not in (accepted or (200, 201)):
            raise RuntimeError(f"{method} {path} answered {status}: {short(reply)}")
        return reply

    try:
        owner_id = rest("GET", "/obp/v6.0.0/users/current", None, owner)["user_id"]
        room = rest("POST", "/obp/v6.0.0/chat-rooms", {"name": f"grpc {args.label}", "description": "rehearsal"}, admin)
        room_id = room["chat_room_id"]
        rest("POST", f"/obp/v6.0.0/chat-rooms/{room_id}/participants", {"user_id": owner_id}, admin)
    except Exception as e:
        record("chat room set-up", {"error": str(e)})
    else:
        chats = chat_rpc.ChatStreamServiceStub(channel)

        def say():
            rest("POST", f"/obp/v6.0.0/chat-rooms/{room_id}/messages", {"content": "hello", "message_type": "text"}, admin)

        listen("StreamMessages", chats.StreamMessages(chat.StreamMessagesRequest(chat_room_id=room_id),
                                                      metadata=auth(owner), timeout=60), say)
        listen("StreamUnreadCounts", chats.StreamUnreadCounts(chat.StreamUnreadCountsRequest(),
                                                              metadata=auth(owner), timeout=60), say)
        others = []
        listen("StreamPresence", chats.StreamPresence(chat.StreamPresenceRequest(chat_room_id=room_id),
                                                      metadata=auth(owner), timeout=60),
               lambda: others.append(chats.StreamPresence(chat.StreamPresenceRequest(chat_room_id=room_id),
                                                          metadata=auth(admin), timeout=60)))
        done = threading.Event()

        def typing_of(wait_for):
            def events():
                time.sleep(wait_for)
                yield chat.TypingEvent(chat_room_id=room_id, is_typing=True)
                done.wait(60)
            return events()

        listener = chats.StreamTyping(typing_of(0), metadata=auth(owner), timeout=60)
        listen("StreamTyping", listener,
               lambda: others.append(chats.StreamTyping(typing_of(1), metadata=auth(admin), timeout=60)))
        done.set()
        for stream in others:
            stream.cancel()

    signals = signal_rpc.SignalChannelsServiceStub(channel)
    channel_name = f"rehearsal-{args.label}"

    def publish():
        return signals.Publish(signal.PublishRequest(channel_name=channel_name, message_type="note",
                                                     payload_json='{"n": 1}'), metadata=auth(admin), timeout=60)

    answer("Publish", lambda: plain(publish()))
    answer("Fetch", lambda: plain(signals.Fetch(signal.FetchRequest(channel_name=channel_name, limit=10),
                                                metadata=auth(admin), timeout=60)))
    answer("ListChannels", lambda: {"mine": [plain(c) for c in signals.ListChannels(
        signal.ListChannelsRequest(), metadata=auth(admin), timeout=60).channels if c.channel_name == channel_name]})
    listen("Subscribe", signals.Subscribe(signal.SubscribeRequest(channel_name=channel_name),
                                          metadata=auth(admin), timeout=60), publish)

    def request_banks():
        call(args.base, "GET", "/obp/v6.0.0/banks", token=admin)

    listen("StreamMetrics", metrics_rpc.MetricsStreamServiceStub(channel).StreamMetrics(
        metrics.StreamMetricsRequest(url_substring="/obp/v6.0.0/banks"), metadata=auth(admin), timeout=60), request_banks)
    listen("StreamLogCacheEntries", logs_rpc.LogCacheStreamServiceStub(channel).StreamLogCacheEntries(
        logs.StreamLogCacheRequest(level=logs.ALL), metadata=auth(admin), timeout=60), request_banks)

    with open(args.out, "w") as f:
        json.dump(found, f, indent=1, sort_keys=True)


def searches(args):
    """Sends a build the search requests of one Elasticsearch, and records what it answers and what it
    sends to Elasticsearch. The server stands behind a proxy of this function, which the build is
    configured to use."""
    with open(args.state) as f:
        state = json.load(f)
    elastic, sent = args.elastic, []

    def to_elastic(method, path, body=None, content_type="application/json"):
        request = urllib.request.Request(elastic + path, data=body, method=method)  # NOSONAR a local server
        request.add_header("Content-Type", content_type)
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                return response.status, response.headers.get("Content-Type"), response.read()
        except urllib.error.HTTPError as e:
            return e.code, e.headers.get("Content-Type"), e.read()

    class Proxy(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def forward(self):
            body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
            sent.append((self.command, self.path, body.decode("utf-8", "replace")))
            status, content_type, answer = to_elastic(self.command, self.path, body or None,
                                                      self.headers.get("Content-Type") or "application/json")
            self.send_response(status)
            self.send_header("Content-Type", content_type or "application/json")
            self.send_header("Content-Length", str(len(answer)))
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(answer)

        do_GET = do_POST = do_PUT = do_DELETE = do_HEAD = forward

        def log_message(self, *ignored):
            pass

    # The same data for each build.
    for index, rows in (("warehouse", 12), ("small", 3), ("metrics", 0)):
        to_elastic("DELETE", f"/{index}")
        lines = []
        for n in range(1, rows + 1):
            lines.append(json.dumps({"index": {"_id": str(n)}}))
            lines.append(json.dumps({"name": ["alpha", "beta", "gamma"][n % 3], "amount": n * 10.1, "quantity": n,
                                     "big": 9007199254740993 + n, "text": "Müller “quoted” €", "nothing": None}))
        if lines:
            status = to_elastic("POST", f"/{index}/_bulk?refresh=true", ("\n".join(lines) + "\n").encode(),
                                "application/x-ndjson")[0]
            if status != 200:
                raise RuntimeError(f"filling the index {index} answered {status}")

    server = http.server.ThreadingHTTPServer(("127.0.0.1", int(args.port)), Proxy)
    threading.Thread(target=server.serve_forever, daemon=True).start()

    admin = login(args.base, state, ADMIN, state["admin_password"])
    for role in ("CanSearchWarehouse", "CanSearchWarehouseStatistics", "CanSearchMetrics"):
        call(args.base, "POST", f"/obp/v6.0.0/users/{state['admin_user_id']}/entitlements",
             {"bank_id": "", "role_name": role}, admin)

    everything = {"query": {"match_all": {}}, "sort": [{"quantity": "asc"}]}
    requests = [("GET", f"/obp/v2.0.0/search/warehouse/{q}", None) for q in (
        "q=alpha", "q=name:beta", "q=name:beta&size=2&sort=quantity:desc&from=1", "q=alpha&df=name",
        "q=nothing-like-this", "q=alpha&search_type=dfs_query_then_fetch", "q=alpha&esType=nothing",
        "source=%7B%22query%22:%7B%22match_all%22:%7B%7D%7D%7D", "q=%28", "size=3")]
    requests += [("GET", f"/obp/v2.0.0/search/metrics/{q}", None) for q in ("q=banks", "q=banks&size=1")]
    requests += [("POST", f"/obp/v3.0.0/search/warehouse/{index}", body) for index, body in (
        ("warehouse", everything), ("warehouse", {**everything, "size": 3}), ("warehouse", {**everything, "size": "2"}),
        ("warehouse", {**everything, "size": 20000}), ("warehouse", {}), ("warehouse", ""), ("warehouse", "not json"),
        ("warehouse", {"query": {"nothing": 1}}), ("small", everything), ("ALL", everything),
        ("warehouse,small", everything), ("elsewhere", everything),
        ("warehouse", {"query": {"match_all": {}}, "aggs": {"names": {"terms": {"field": "name.keyword"}}}, "size": 0}))]
    requests += [("POST", f"/obp/v3.0.0/search/warehouse/statistics/{index}/{field}", body) for index, field, body in (
        ("warehouse", "quantity", {"query": {"match_all": {}}}), ("warehouse", "amount", {"query": {"match_all": {}}, "size": 0}),
        ("small", "quantity", {"query": {"match_all": {}}}), ("ALL", "quantity", {"query": {"match_all": {}}}),
        ("warehouse", "name", {"query": {"match_all": {}}}), ("warehouse", "missing", {"query": {"match_all": {}}}),
        ("elsewhere", "quantity", {"query": {"match_all": {}}}))]

    def volatile_dropped(value):
        if isinstance(value, dict):
            return {k: volatile_dropped(v) for k, v in value.items() if k not in ("took", "_scroll_id", "index_uuid")}
        return [volatile_dropped(v) for v in value] if isinstance(value, list) else value

    found = {}
    for method, path, body in requests:
        before = len(sent)
        status, answer = call(args.base, method, path, body, admin)
        calls = [list(c) for c in sent[before:] if not c[1].startswith("/metrics")]
        name = f"{method} {path} {short(body, 80) if body is not None else ''}".strip()
        found[name] = {"status": status, "answer": volatile_dropped(answer), "sent to Elasticsearch": calls}
        print(f"SEARCH|{args.label}|{name}|{status}|{short(found[name]['answer'], 160)}")

    # The metrics of the requests above are written after they are answered.
    time.sleep(8)
    shapes = sorted({f"{method} {path} " + ",".join(sorted(fields_of(body))) for method, path, body in sent
                     if path.startswith("/metrics")})
    found["what is written for the metrics"] = shapes
    for shape in shapes:
        print(f"SEARCH|{args.label}|metrics|{shape}")
    server.shutdown()
    with open(args.out, "w") as f:
        json.dump(found, f, indent=1, sort_keys=True)


JAVA_BANK_BODY = """package code.bankconnectors;
import com.openbankproject.commons.model.*;
import java.util.function.Function;
import java.util.function.Supplier;
public class RehearsalJavaBank implements Supplier<Function<Object[], Object>> {
    private Object apply(Object[] args) {
        return new BankCommons((BankId) args[0], "java short", "java full", "logo", "site", "OBP", "addr", "bic", "nid");
    }
    @Override
    public Function<Object[], Object> get() { return this::apply; }
}
"""
JS_BANK_BODY = """const [bankId] = args;
const later = async () => "js full";
return {"bankId": {"value": "js:" + bankId}, "shortName": "js short", "fullName": await later(), "logoUrl": "logo",
  "websiteUrl": "site", "bankRoutingScheme": "OBP", "bankRoutingAddress": "addr", "swiftBic": "bic", "nationalIdentifier": "nid"};"""

# Calls the stored message doc that the path names, and answers what it returned as text.
MESSAGE_CALLER_BODY = ENDPOINT_BODY.split("%s")[0] + """
    val process = pathParams("MY_USER_ID")
    code.bankconnectors.DynamicConnector.invoke(None, process, Array(com.openbankproject.commons.model.BankId("from-the-caller")), Some(callContext))
      .asInstanceOf[Future[Box[(AnyRef, Option[CallContext])]]].map { box =>
        val text = box.map(_._1.toString).openOr("nothing: " + box)
        (ResponseRootJsonClass(process, text, requestEntity.age, requestEntity.hobby), HttpCode.`200`(callContext.callContext))
      }
"""


def connector_methods(source):
    """The methods of Connector.scala and the names of their parameters."""
    text = re.sub(r"//[^\n]*", "", re.sub(r"/\*.*?\*/", "", source, flags=re.S))
    found = {}
    for m in re.finditer(r"(?m)^  def (\w+)\s*(?:\[[^\]]*\])?\s*\(", text):
        depth, part, names = 0, "", []
        for c in text[m.end():]:
            if c == ")" and depth == 0:
                break
            depth += (c in "([{") - (c in ")]}")
            if c == "," and depth == 0:
                names.append(part)
                part = ""
            else:
                part += c
        names = [n.split(":")[0].strip() for n in names + [part] if n.strip()]
        if names:
            found[m.group(1)] = names
    return found


# Ways to write stored code that a compiler can turn into different calls. Each one goes into an
# endpoint, and the calls that the allowlist finds in it are compared.
CALL_FORMS = {
    "an object made with apply": 'val made = com.openbankproject.commons.model.BankId("x")',
    "an object made with new": 'val made = new com.openbankproject.commons.model.BankId("x")',
    "named arguments": 'val made = com.openbankproject.commons.model.BankRoutingJson(address = "a", scheme = "s")',
    "a default argument of a case class": """val made = com.openbankproject.commons.model.BankCommons(
      com.openbankproject.commons.model.BankId("x"), "s", "f", "l", "w", "OBP", "a", "b", "n")""",
    "copy": 'val made = new com.openbankproject.commons.model.BankRoutingJson("s", "a").copy(address = "b")',
    "a case class pattern": """val made = new com.openbankproject.commons.model.BankRoutingJson("s", "a") match {
      case com.openbankproject.commons.model.BankRoutingJson(scheme, _) => scheme }""",
    "a case class pattern on another type": """val made = (new com.openbankproject.commons.model.BankRoutingJson("s", "a"): Any) match {
      case com.openbankproject.commons.model.BankRoutingJson("s", address) => address
      case _ => "" }""",
    "a pattern in a for": """val made = for (com.openbankproject.commons.model.BankRoutingJson(scheme, address) <-
      List(new com.openbankproject.commons.model.BankRoutingJson("s", "a"))) yield scheme + address""",
    "a pattern in a val": """val com.openbankproject.commons.model.BankRoutingJson(scheme, address) =
      new com.openbankproject.commons.model.BankRoutingJson("s", "a")""",
    "a pattern of an extractor": """val made = "x" match { case com.openbankproject.commons.model.BankId(id) => id.value }""",
    "a type pattern": """val made = (new com.openbankproject.commons.model.BankId("x"): Any) match {
      case id: com.openbankproject.commons.model.BankId => id.value
      case _ => "" }""",
    "collect": """val made = List[Any](new com.openbankproject.commons.model.BankRoutingJson("s", "a")).collect {
      case com.openbankproject.commons.model.BankRoutingJson(scheme, _) => scheme }""",
    "a companion as a function": 'val made = List("x").map(com.openbankproject.commons.model.BankId(_))',
    "a companion passed on": 'val made = List("x").map(com.openbankproject.commons.model.BankId.apply)',
    "equality": """val made = new com.openbankproject.commons.model.BankId("x") == new com.openbankproject.commons.model.BankId("y")""",
    "text of an object": 'val made = s"${new com.openbankproject.commons.model.BankId("x")}"',
    "a method as a function": 'val made = List("a").map(code.api.util.APIUtil.getPropsValue(_: String))',
    "a default argument of a method": """val made = code.api.util.NewStyle.function.tryons("message", 400, Some(callContext)) { 1 }""",
    "a Manifest": 'val made = code.api.util.APIUtil.unboxFull(net.liftweb.common.Full("x"))',
    "a request to the bank": """val made = code.api.util.NewStyle.function.getBank(new com.openbankproject.commons.model.BankId("x"), Some(callContext))
      .map(_._1.bankId.value)""",
    "a for over futures": """val made = for {
      (bank, cc) <- code.api.util.NewStyle.function.getBank(new com.openbankproject.commons.model.BankId("x"), Some(callContext))
      (banks, _) <- code.api.util.NewStyle.function.getBanks(cc)
    } yield banks.size + bank.shortName""",
    "a constant": 'val made = code.api.util.ErrorMessages.BankNotFound',
    "a nested object": 'val made = code.api.util.ApiRole.canCreateBank.toString',
    "an enumeration": 'val made = com.openbankproject.commons.model.enums.AccountAttributeType.withName("STRING").toString',
    "an implicit class": """import com.openbankproject.commons.util.JsonAliases._
    val made = ("a" -> (org.json4s.JString("b"): org.json4s.JValue)).name""",
    "decompose": 'val made = org.json4s.Extraction.decompose(new com.openbankproject.commons.model.BankId("x"))',
    "an anonymous class of an OBP trait": """val made = new com.openbankproject.commons.util.JsonAble {
      override def toJValue(implicit format: org.json4s.Formats): org.json4s.JValue = org.json4s.JNothing }""",
    "a local case class": """case class Mine(id: com.openbankproject.commons.model.BankId)
    val made = Mine(new com.openbankproject.commons.model.BankId("x")) match { case Mine(id) => id.value }""",
    "a copy of the call context": 'val made = callContext.copy(url = "x").url',
    "a value in a closure": 'val made = () => callContext.user.map(_.userId).openOr("")',
    "a lazy value": 'lazy val made = code.api.util.APIUtil.generateUUID()',
    "a by-name argument": 'val made = net.liftweb.util.Helpers.tryo(code.api.util.APIUtil.generateUUID())',
    "an exception that is caught": """val made = try { code.api.util.APIUtil.generateUUID() } catch {
      case e: code.api.JsonResponseException => e.getMessage }""",
}


def scala_connector_body(name, parameters):
    return f"_root_.code.bankconnectors.LocalMappedConnector.{name}({', '.join(parameters)})"

# Classes and objects declared in an endpoint. `made` is the text that the endpoint answers with.
LOCAL_FORMS = {
    "the name of a case class": 'case class P(a: Int); val made = P(1).getClass.getSimpleName + P(1).toString + P',
    "the name of an object": 'object O { val a = 1 }; val made = O.getClass.getSimpleName + O.a',
    "the name of a case object": 'case object O; val made = O.getClass.getSimpleName + O + O.productPrefix',
    "one name in two methods": """def one = { object O { val a = 1 }; O.getClass.getSimpleName + O.a }
    def two = { object O { val a = 2 }; O.getClass.getSimpleName + O.a }
    val made = one + two""",
    "a class and its companion": 'class P(val a: Int); object P { def of(i: Int) = new P(i) }; val made = P.of(3).a + P.getClass.getSimpleName + P.of(1).getClass.getSimpleName',
    "a case class and its companion in two methods": """def one = { case class P(a: Int); object P { def of(i: Int) = new P(i) }; P.of(1).toString + P.getClass.getSimpleName }
    def two = { case class P(b: String); object P { def of(i: Int) = new P("b" + i) }; P.of(2).toString + P.getClass.getSimpleName }
    val made = one + two""",
    "an object in an object": 'object O { object I { val a = 1 }; class C }; val made = O.I.a + O.I.getClass.getSimpleName + (new O.C).getClass.getSimpleName',
    "an object in a method of an object": 'object V { def f = { object V { val k = 1 }; V.k + V.getClass.getSimpleName } }; val made = V.f + V.getClass.getSimpleName',
    "a class in a method of a class": 'class V { def f = { class V { val k = 1 }; (new V).k + (new V).getClass.getSimpleName } }; val made = (new V).f',
    "a class in a function": 'val made = List(1, 2).map { i => case class T(z: Int); object U { val u = i }; T(i).toString + U.u + U.getClass.getSimpleName }.mkString',
    "a sealed trait": """sealed trait S; case object A extends S; case class B(i: Int) extends S
    def text(s: S) = s match { case A => "A"; case B(i) => "B" + i }
    val made = text(A) + text(B(2)) + B(3)""",
    "an enumeration": 'object Colour extends Enumeration { val Red, Green = Value }; val made = Colour.values.mkString(",") + Colour.withName("Red").id',
    "an exception": 'case class Wrong(m: String) extends Exception(m); val made = try { throw Wrong("w") } catch { case e: Wrong => e.getClass.getSimpleName + e.m }',
    "names that begin alike": 'class P; class P1; object P2; case class P12(a: Int); val made = List[Any](new P, new P1, P2, P12(1)).map(_.getClass.getSimpleName).mkString(",")',
    "a class with type parameters": 'class Box2[T](val t: T) { def map[U](f: T => U) = new Box2(f(t)) }; val made = new Box2(1).map(_ + 1).map("b" + _).t',
    "a class that uses a value around it": 'val k = 5; class W { def go = k + 1 }; object W2 { def go = k + 2 }; val made = "" + (new W).go + W2.go',
    "a lazy value in an object": 'object O { lazy val a = { object I { val b = 2 }; I.b }; var n = 0 }; O.n += 1; val made = "" + O.a + O.n',
    "a recursive object": 'object F { def fact(i: Int): Int = if (i < 2) 1 else i * fact(i - 1) }; val made = "" + F.fact(5)',
    "an implicit class": 'implicit class Doubled(val i: Int) { def dbl = i * 2 }; val made = "" + 2.dbl',
    "an anonymous class of a local trait": 'trait T { def a = 1; def b: Int }; val made = "" + new T { def b = 2 }.b',
    "an exact match on the class": 'case class P(a: Int); case class Q(a: Int); val made = List[Any](P(1), Q(1)).collect { case p: P => "P" + p.a; case Q(a) => "Q" + a }.mkString',
    "a hash map with local keys": 'case class K(a: Int); object O; val made = "" + Map[Any, Int](K(1) -> 1, O -> 2).apply(K(1)) + Set[Any](K(1), K(1), O).size',
    "JSON into a local case class": 'case class P(a: Int, b: Option[String]); val made = com.openbankproject.commons.util.JsonAliases.parse("{\\"a\\":1}").extract[P].toString',
    "JSON into local classes in two methods": """def one = { case class P(a: Int); com.openbankproject.commons.util.JsonAliases.parse("{\\"a\\":1}").extract[P].a }
    def two = { case class P(a: Int); object P; com.openbankproject.commons.util.JsonAliases.parse("{\\"a\\":2}").extract[P].a }
    val made = "" + one + two""",
}

# A call that the allowlist does not name, in a class or an object of the endpoint. It has to be refused.
FORBIDDEN = 'code.api.util.APIUtil.generateUUID()'
HIDDEN_FORMS = {name: text.replace("CALL", FORBIDDEN) for name, text in {
    "a method of a class": 'class H { def go = CALL }; val made = (new H).go',
    "a method of an object": 'object H { def go = CALL }; val made = H.go',
    "a value of an object": 'object H { val go = CALL }; val made = H.go',
    "a lazy value of an object": 'object H { lazy val go = CALL }; val made = H.go',
    "the constructor of a class": 'class H { val go = CALL }; val made = (new H).go',
    "a case class": 'case class H(a: Int) { def go = CALL }; val made = H(1).go',
    "the companion of a case class": 'case class H(a: Int); object H { def go = CALL }; val made = H.go',
    "one of two objects of one name": 'def one = { object H { def go = "a" }; H.go }; def two = { object H { def go = CALL }; H.go }; val made = one + two',
    "an object in a method of an object": 'object H { def f = { object H { def go = CALL }; H.go } }; val made = H.f',
    "an object in an object": 'object H { object I { def go = CALL } }; val made = H.I.go',
    "a function in an object": 'object H { def go = List(1).map(_ => CALL).head }; val made = H.go',
    "a trait": 'trait T { def go = CALL }; object H extends T; val made = H.go',
    "an override": 'trait T { def go: String }; class H extends T { def go = CALL }; val t: T = new H; val made = t.go',
    "an object in a function": 'val made = List(1).map { i => object H { def go = CALL }; H.go }.head',
    "a default argument": 'class H { def go(a: String = CALL) = a }; val made = (new H).go()',
    "an apply method": 'object H { def apply(i: Int) = CALL }; val made = H(1)',
    "an unapply method": 'object H { def unapply(i: Int): Option[String] = Some(CALL) }; val made = 1 match { case H(s) => s }',
    "an anonymous class": 'trait T { def go: String }; val made = new T { def go = CALL }.go',
}.items()}


def stored_code(args):
    """Code an operator stored on the older build, in all three languages, and what each build does with it.
    start           stores a body for every connector method, message docs and an endpoint that calls them
    approvals       (approval switched on) changes some of it: one half is approved, the other half waits
    from, to        (approval switched on) approves what waits, then runs everything that is stored
    from-all, to-all            saves every connector method in every language, then runs the JavaScript ones
    from-limited, to-limited    (only listed OBP methods may be called) saves and runs again"""
    with open(args.state) as f:
        state = json.load(f)
    base, admin, owner = args.base, state["admin_token"], state["owner"]
    side, _, phase = args.label.partition("-")
    answers = {}

    def encoded(body):
        return urllib.parse.quote(body, safe="")

    def record(name, answer, keep_body=True):
        """The wording of a refusal comes from the compiler, so only the error code of it is compared."""
        status, body = answer
        good = 200 <= status < 300
        answers[name] = {"status": status, "body": normalised(body) if good and keep_body else error_code(body)}
        if not good:
            print(f"STOREDCODE|{args.label}|refused|{name}|{status}|{short(body, 700)}")
        return body if good and isinstance(body, dict) else {}

    def put_method(name, language, body, title=None, keep=False):
        path = f"/obp/v4.0.0/management/connector-methods/{state['connector_methods'][name]}"
        answer = call(base, "PUT", path, {"method_body": encoded(body), "programming_lang": language}, admin, timeout=300)
        return record(title or f"save {language} {name}", answer, keep)

    def message_doc(process, language, body):
        return {"process": process, "message_format": "rest", "description": f"Rehearsal {process}", "outbound_topic": "out",
                "inbound_topic": "in", "example_outbound_message": {"a": 1}, "example_inbound_message": {"b": 2},
                "outbound_avro_schema": "", "inbound_avro_schema": "", "adapter_implementation": "none",
                "method_body": encoded(body), "programming_lang": language}

    message_docs = {"rehearsal.scala": ("Scala", CONNECTOR_BODY), "rehearsal.java": ("Java", JAVA_BANK_BODY), "rehearsal.js": ("Js", JS_BANK_BODY)}

    def save_everything(languages):
        methods = [(language, name) for language in languages for name in state["connector_bodies"]]

        def save(one):
            language, name = one
            return put_method(name, language, state["connector_bodies"][name][language])
        with concurrent.futures.ThreadPoolExecutor(3) as pool:
            list(pool.map(save, methods))

    def run_docs():
        for name in state["docs"]:
            path = f"/obp/dynamic-endpoint/dynamic-resource-doc/{name}/user-1"
            if name != "rehearsalMessages":
                record(f"run endpoint {name}", call(base, "POST", path, {"name": "Jhon", "age": 12, "hobby": ["coding"]}, admin, timeout=300))
                continue
            for process in message_docs:
                record(f"run message doc {process}", call(base, "POST", path.replace("user-1", process), {"name": "Jhon", "age": 12}, admin, timeout=300))
        record("run connector method getBank", call(base, "GET", "/obp/v6.0.0/banks/rehearsal-dynamic-bank", token=admin, timeout=300))

    def route(name):
        status, body = call(base, "POST", "/obp/v3.1.0/management/method_routings", {
            "method_name": name, "connector_name": "internal", "is_bank_id_exact_match": False, "bank_id_pattern": ".*", "parameters": []}, admin)
        if status != 201:
            print(f"SKIPPED|route {name}|{status} {short(body, 200)}")
            return None
        return body["method_routing_id"]

    def unroute(routing_id):
        if routing_id:
            call(base, "DELETE", f"/obp/v3.1.0/management/method_routings/{routing_id}", token=admin)

    battery = [r for r in connector_battery(state) if r[0] == "GET"]

    def ask(prefix):
        def one(request):
            verb, path, body, token = request
            status, answer = call(base, verb, path, body, token, timeout=300)
            answers[f"{prefix}{verb} {path.replace(owner['account'], 'ACCOUNT')}"] = {
                "status": status, "body": normalised(answer) if status == 200 else error_code(answer)}
        # One at a time: two requests in the same JavaScript body at once make either build answer 500.
        for request in battery:
            one(request)

    def change(name, path, body):
        """Asks for a change, which has to wait for the approval of somebody else."""
        request = record(f"ask to change {name}", call(base, "PUT", path, body, admin, timeout=300), False)
        return {"id": request.get("dynamic_change_request_id"), "hash": request.get("payload_hash"), "name": name}

    def approve(request):
        path = f"/obp/v7.0.0/management/dynamic-change-requests/{request['id']}"
        record(f"read the request to change {request['name']}", call(base, "GET", path, token=owner["token"]))
        record(f"approve the change of {request['name']}", call(base, "POST", f"{path}/approval",
               {"payload_hash": request["hash"], "checker_comment": "rehearsal"}, owner["token"], timeout=300))

    if args.label == "start":
        with open(args.connector) as f:
            methods = connector_methods(f.read())
        status, docs = call(base, "GET", "/obp/v6.0.0/message-docs/rest_vMar2019", token=admin, timeout=600)
        examples = {d["process"].split(".")[-1]: d["example_inbound_message"].get("data") for d in docs["message_docs"]} if status == 200 else {}
        state["connector_bodies"] = {name: {
            "Scala": scala_connector_body(name, parameters),
            "Java": JAVA_BANK_BODY,
            "Js": f"return {json.dumps(examples.get(name))};"} for name, parameters in methods.items()}
        state["connector_methods"] = {m["method_name"]: m["connector_method_id"] for m in
                                      call(base, "GET", "/obp/v4.0.0/management/connector-methods", token=admin)[1]["connector_methods"]}

        def create(name):
            if name not in state["connector_methods"]:
                made = record(f"save Scala {name}", call(base, "POST", "/obp/v4.0.0/management/connector-methods", {
                    "method_name": name, "programming_lang": "Scala",
                    "method_body": encoded(state["connector_bodies"][name]["Scala"])}, admin, timeout=300), False)
                if not made:  # the older build cannot take this body: a body it can take gives the method its row
                    made = call(base, "POST", "/obp/v4.0.0/management/connector-methods", {
                        "method_name": name, "programming_lang": "Js", "method_body": encoded("return null;")}, admin, timeout=300)[1]
                state["connector_methods"][name] = made.get("connector_method_id") if isinstance(made, dict) else None
            else:
                put_method(name, "Scala", state["connector_bodies"][name]["Scala"])
        with concurrent.futures.ThreadPoolExecutor(3) as pool:
            list(pool.map(create, list(state["connector_bodies"])))
        for name in [n for n, key in state["connector_methods"].items() if not key]:
            print(f"SKIPPED|connector method {name}|the older build stores no body for it")
            state["connector_methods"].pop(name)
            state["connector_bodies"].pop(name)
        save_everything(["Java", "Js"])
        state["saved_by_from"] = dict(answers)
        # What stays stored: Java for the bank, JavaScript for a third of the methods with an example, Scala for the others.
        documented = sorted(n for n in state["connector_bodies"] if examples.get(n) is not None)
        state["stored_language"] = {n: "Scala" for n in state["connector_bodies"] if answers[f"save Scala {n}"]["status"] < 300}
        state["stored_language"].update({n: "Js" for n in documented[::3]})
        state["stored_language"]["getBank"] = "Java"
        for name, language in state["stored_language"].items():
            put_method(name, language, state["connector_bodies"][name][language], f"store {name}")
        stored = {}
        for process, (language, body) in message_docs.items():
            stored[process] = record(f"store message doc {process}", call(base, "POST", "/obp/v4.0.0/management/dynamic-message-docs",
                                     message_doc(process, language, body), admin, timeout=300)).get("dynamic_message_doc_id")
        state["message_docs"] = stored
        # One endpoint for each form, so that no answer comes from the cache of the endpoint before it.
        state["forms"] = {}
        for kind, all_forms in (("local", LOCAL_FORMS), ("hidden", HIDDEN_FORMS)):
            for number, (name, form) in enumerate(all_forms.items()):
                endpoint = f"rehearsal{kind.title()}{number}"
                if record(f"store {kind} {name}", call(base, "POST", "/obp/v4.0.0/management/dynamic-resource-docs",
                          dynamic_doc(endpoint, ENDPOINT_BODY.replace("requestEntity.name", "made") % form), admin, timeout=300), False):
                    state["forms"][f"{kind} {name}"] = endpoint
        made = record("store endpoint rehearsalMessages", call(base, "POST", "/obp/v4.0.0/management/dynamic-resource-docs",
                      dynamic_doc("rehearsalMessages", MESSAGE_CALLER_BODY), admin, timeout=300))
        if made:
            state["docs"]["rehearsalMessages"] = made["dynamic_resource_doc_id"]
        run_docs()
        owner["user_id"] = call(base, "GET", "/obp/v6.0.0/users/current", token=owner["token"])[1]["user_id"]
        for role in ("CanApproveDynamicChangeRequest", "CanGetDynamicChangeRequests"):
            record(f"grant {role}", call(base, "POST", f"/obp/v6.0.0/users/{owner['user_id']}/entitlements", {"bank_id": "", "role_name": role}, admin))

    elif args.label == "approvals":
        rules = sorted(state["rules"])
        changed_doc = lambda name: change(f"endpoint {name}", f"/obp/v4.0.0/management/dynamic-resource-docs/{state['docs'][name]}",
                                          dynamic_doc(name, ENDPOINT_BODY % "val changed = true"))
        changed_message = lambda process: change(f"message doc {process}", f"/obp/v4.0.0/management/dynamic-message-docs/{state['message_docs'][process]}",
                                                 message_doc(process, message_docs[process][0], message_docs[process][1] + "\n// changed\n"))
        changed_method = lambda name: change(f"connector method {name}", f"/obp/v4.0.0/management/connector-methods/{state['connector_methods'][name]}", {
            "programming_lang": state["stored_language"][name],
            "method_body": encoded(state["connector_bodies"][name][state["stored_language"][name]] + "\n// changed\n")})
        changed_rule = lambda name: change(f"ABAC rule {name}", f"/obp/v6.0.0/management/abac-rules/{state['rules'][name]['id']}", {
            "rule_name": f"rehearsal {name}", "rule_code": state["rules"][name]["code"] + " // changed", "description": name,
            "policy": "account-access", "is_active": True})
        scala_method = next(n for n in ("getBranches", "getAtms", "getBanks") if state["stored_language"].get(n) == "Scala")
        asked = [changed_doc("rehearsalPlain"), changed_message("rehearsal.scala"), changed_method("getBank"), changed_rule(rules[0])]
        state["waiting"] = [changed_doc("rehearsalDoWhile"), changed_message("rehearsal.js"), changed_message("rehearsal.java"),
                            changed_method(scala_method), changed_rule(rules[1])]
        for request in asked:
            approve(request)
        run_docs()

    elif phase == "":
        run_docs()
        for request in state["waiting"]:
            approve(request)
        run_docs()
        for name, rule in state["rules"].items():
            record(f"run ABAC rule {name}", call(base, "POST", f"/obp/v6.0.0/management/abac-rules/{rule['id']}/execute",
                                                 {"user_id": state["admin_user_id"]}, admin, timeout=300))
        routed = {name: route(name) for name in state["stored_language"]}
        ask("every method stored: ")
        for routing_id in routed.values():
            unroute(routing_id)
        ask("no method routed: ")

    elif phase == "all":
        if side == "from":
            answers.update(state["saved_by_from"])
            save_everything(["Js"])
        else:
            save_everything(["Scala", "Java", "Js"])
        # One method at a time: a method that answers its example takes the others along with it.
        ask("")
        plain = dict(answers)
        for name in state["connector_bodies"]:
            if state["connector_bodies"][name]["Js"] == "return null;":
                continue
            routing_id = route(name)
            ask(f"{name}: ")
            unroute(routing_id)
            for key in [k for k in answers if k.startswith(f"{name}: ")]:
                if answers[key] == plain.get(key[len(name) + 2:]):
                    del answers[key]  # the request does not use the method

    elif phase == "limited":
        run_docs()
        chosen = sorted(state["connector_bodies"])[::12] + ["getBank"]
        for name in chosen:
            for language in ("Scala", "Java", "Js"):
                put_method(name, language, state["connector_bodies"][name][language])
        for name, form in CALL_FORMS.items():
            status, body = call(base, "PUT", f"/obp/v4.0.0/management/dynamic-resource-docs/{state['docs']['rehearsalPlain']}",
                                dynamic_doc("rehearsalPlain", ENDPOINT_BODY % form), admin, timeout=300)
            text = body.get("message", "") if isinstance(body, dict) else str(body)
            named = re.search(r"forbidden method\.\s*\[(.*)\]", text)
            answers[f"calls of {name}"] = {"status": status, "calls": sorted(set(named.group(1).split(", "))) if named else short(text, 700)}
        # The name of the answer is what the form made, so every form is saved, run and compared.
        answering = ENDPOINT_BODY.replace("requestEntity.name", "made")
        for kind, all_forms in (("local", LOCAL_FORMS), ("hidden", HIDDEN_FORMS)):
            for name, form in all_forms.items():
                status, body = call(base, "PUT", f"/obp/v4.0.0/management/dynamic-resource-docs/{state['docs']['rehearsalPlain']}",
                                    dynamic_doc("rehearsalPlain", answering % form), admin, timeout=300)
                text = body.get("message", "") if isinstance(body, dict) else str(body)
                named = re.search(r"forbidden method\.\s*\[(.*)\]", text)
                answer = {"saved": status, "calls": sorted(set(named.group(1).split(", "))) if named else "" if status < 300 else short(text, 400)}
                answers[f"{kind} {name}"] = {"status": status, **answer}
                print(f"STOREDCODE|{args.label}|{kind} form|{name}|{json.dumps(answer)}")
        put_method("getBank", "Scala", CONNECTOR_BODY, "save Scala getBank without a call")
        put_method("getBank", "Scala", "NewStyle.function.getBank(bankId, callContext).map(b => Full(b))", "save Scala getBank with an allowed call")
        for process, (language, body) in message_docs.items():
            record(f"save message doc {process}", call(base, "PUT", f"/obp/v4.0.0/management/dynamic-message-docs/{state['message_docs'][process]}",
                                                       message_doc(process, language, body), admin, timeout=300), False)
        for name, body, language in [("rehearsalPlain", ENDPOINT_BODY % "", "Scala"), ("rehearsalJava", JAVA_BODY, "Java"),
                                     ("rehearsalMessages", MESSAGE_CALLER_BODY, "Scala"),
                                     ("rehearsalDoWhile", ENDPOINT_BODY % "code.users.Users.users.vend.getUserByUserId(myUserId)", "Scala")]:
            if name not in state["docs"]:
                continue
            record(f"save endpoint {name}", call(base, "PUT", f"/obp/v4.0.0/management/dynamic-resource-docs/{state['docs'][name]}",
                                                 dynamic_doc(name, body, language), admin, timeout=300), False)
        run_docs()

    for name, endpoint in (state["forms"] if args.label not in ("start", "approvals") else {}).items():
        status, body = call(base, "POST", f"/obp/dynamic-endpoint/dynamic-resource-doc/{endpoint}/user-1",
                            {"name": "Jhon", "age": 12, "hobby": ["coding"]}, admin, timeout=600)
        good = status < 300 and isinstance(body, dict)
        made = body.get("name") if good else short(body, 300)
        if good and name.startswith("hidden"):
            made = re.sub(r"[0-9a-f-]{36}", "UUID", made)
        answers[f"stored {name}"] = {"status": status, "made": made}
        print(f"STOREDCODE|{args.label}|stored form|{name}|{status}|{made}")

    if args.label in ("start", "approvals"):
        with open(args.state, "w") as f:
            json.dump(state, f)
    with open(args.out, "w") as f:
        json.dump(answers, f, indent=1, sort_keys=True)
    statuses = {}
    for name, a in answers.items():
        kind = name.split(" ")[0]
        statuses.setdefault(kind, {}).setdefault(a["status"], 0)
        statuses[kind][a["status"]] += 1
    print(f"STOREDCODE|{args.label}|{len(answers)} answers, by status {json.dumps(statuses, sort_keys=True)}")


def fields_of(body):
    """The names and JSON types of the fields of a document."""
    try:
        document = json.loads(body) if body else {}
    except ValueError:
        return ["not JSON"]
    return [f"{k}:{type(v).__name__}" for k, v in document.items()] if isinstance(document, dict) else [type(document).__name__]


def compare_calls(args):
    with open(args.first) as f:
        first = json.load(f)
    with open(args.new) as f:
        new = json.load(f)
    lines = []
    for name in sorted(set(first) | set(new)):
        if name in first and name in new:
            found = [f"{path or '.'} {kind}: {short(x, 100)} -> {short(y, 100)}"
                     for path, kind, x, y in differences(first[name], new[name])]
            if found:
                lines.append(f"{args.kind}DIFF|{name}|{short('; '.join(found), 700)}")
        else:
            lines.append(f"{args.kind}DIFF|{name}|only seen by {'FROM' if name in first else 'TO'}")
    lines.append(f"{args.kind}COMPARE|{len(set(first) | set(new))} compared, {len(lines)} differences")
    text = "\n".join(line.replace("\n", "\\n") for line in lines)
    with open(args.out, "w") as f:
        f.write(text + "\n")
    print(text)


def filled(template, known):
    return "/".join(known.get(part, "rehearsal-none" if re.fullmatch(r"[A-Z][A-Z0-9_]+", part) else part) for part in template.split("/"))


def with_known_ids(value, known, state):
    """Points the ids of an example body at objects that exist, and its money at the owner's account."""
    if isinstance(value, list):
        return [with_known_ids(v, known, state) for v in value]
    if not isinstance(value, dict):
        return value
    filled_in = {}
    for k, v in value.items():
        if k == "to" and isinstance(v, dict) and "bank_id" in v and "account_id" in v:
            filled_in[k] = {"bank_id": state["target"]["bank"], "account_id": state["target"]["account"]}
        elif k.endswith("_id") and isinstance(v, str) and k.upper() in known:
            filled_in[k] = known[k.upper()]
        elif k == "currency" and isinstance(v, str):
            filled_in[k] = state["owner"]["currency"]
        else:
            filled_in[k] = with_known_ids(v, known, state)
    return filled_in


def each_value(value, change):
    """The same body with every single value replaced."""
    if isinstance(value, dict):
        return {k: each_value(v, change) for k, v in value.items()}
    if isinstance(value, list):
        return [each_value(v, change) for v in value]
    return change(value)


def each_null(value, path=""):
    """A copy of the body per value in it, with that one value null. One element stands for a list."""
    if isinstance(value, dict):
        for k, v in value.items():
            for name, changed in each_null(v, f"{path}.{k}" if path else k):
                yield name, {**value, k: changed}
    elif isinstance(value, list):
        for name, changed in each_null(value[0], f"{path}[]") if value else []:
            yield name, [changed] + value[1:]
    else:
        yield path, None


# Bodies with values of the wrong type: how a body is read into objects is what a compiler change
# is most likely to alter.
MISTYPED = [
    ("numbers as text", lambda v: json.dumps(v) if isinstance(v, (int, float)) else v),
    ("text as numbers", lambda v: 1234 if isinstance(v, str) else v),
    ("fractions", lambda v: v + 0.5 if isinstance(v, (int, float)) and not isinstance(v, bool) else v),
    ("nulls", lambda v: None),
]


def write_requests(base, admin):
    """Requests per documented POST or PUT operation: with its example body, with an empty one, with
    mistyped copies of the example and with one value at a time null."""
    operations, deletions = {}, {}
    for version in DOC_VERSIONS:
        status, body = call(base, "GET", f"/obp/v6.0.0/resource-docs/{version}/obp", token=admin, timeout=600)
        if status != 200:
            continue
        for doc in body.get("resource_docs", []):
            url, verb = doc["specified_url"], doc["request_verb"]
            if verb == "DELETE" and not NOT_WRITTEN.search(url) and not NOT_DELETED.search(url):
                deletions.setdefault(doc["operation_id"], url)
            if verb not in ("POST", "PUT") or NOT_WRITTEN.search(url):
                continue
            # Changing a view can take the caller's own access away.
            if verb == "PUT" and "views/" in url:
                continue
            operations.setdefault(doc["operation_id"], (verb, url, doc.get("example_request_body")))
    requests = []
    # What lies higher first, so that an object exists when something is made below it. The ids are
    # filled in when a request is sent, because each build makes its own.
    for operation, (verb, url, example) in sorted(operations.items(), key=lambda o: (o[1][1].count("/"), o[1][1], o[0])):
        variants = [("example", example), ("empty", {})]
        for name, change in MISTYPED:
            changed = each_value(example, change)
            # Compared as text, because 1 and True and 1.0 are equal in Python.
            if isinstance(example, (dict, list)) and json.dumps(changed) != json.dumps(example):
                variants.append((name, changed))
        # With everything null, the first value to fail hides the rest.
        if isinstance(example, (dict, list)):
            seen = {json.dumps(payload) for _, payload in variants}
            variants += [(f"null {name}", changed) for name, changed in each_null(example)
                         if json.dumps(changed) not in seen]
        for variant, payload in variants:
            requests.append({"key": f"{verb} {operation} {url} [{variant}]", "verb": verb, "template": url, "body": payload})
    # Last, and what lies below first.
    for operation, url in sorted(deletions.items(), key=lambda d: (-d[1].count("/"), d[0])):
        for variant in ("first", "again"):
            requests.append({"key": f"DELETE {operation} {url} [{variant}]", "verb": "DELETE", "template": url, "body": None})
    return requests


def harvest(value, made):
    """Remembers the first value of every field whose name ends in _id."""
    if isinstance(value, dict):
        for k, v in value.items():
            if k.endswith("_id") and isinstance(v, str) and v:
                made.setdefault(k.upper(), v)
            harvest(v, made)
    elif isinstance(value, list):
        for v in value:
            harvest(v, made)


def shape_of(value, path=""):
    if isinstance(value, dict):
        return {p for k, v in value.items() for p in shape_of(v, f"{path}.{k}")} or {f"{path}:object"}
    if isinstance(value, list):
        return {p for v in value for p in shape_of(v, f"{path}[]")} or {f"{path}:array"}
    return {f"{path}:{type(value).__name__}"}


def harvest_created(template, body, made):
    """An answer that only says "id" names it after what was asked for: a chat room, a transaction request."""
    harvest(body, made)
    names = [part for part in template.split("/") if part and not re.fullmatch(r"[A-Z][A-Z0-9_]+", part)]
    if isinstance(body, dict) and isinstance(body.get("id"), str) and body["id"] and names:
        made.setdefault(names[-1].rstrip("s").replace("-", "_").upper() + "_ID", body["id"])


def writes(args):
    base = args.base
    with open(args.state) as f:
        state = json.load(f)
    admin, owner = state["admin_token"], state["owner"]
    known = {"BANK_ID": BANK, "ACCOUNT_ID": owner["account"], "VIEW_ID": "owner", "USER_ID": state["admin_user_id"],
             "USERNAME": ADMIN, "PROVIDER": "http%3A%2F%2F127.0.0.1%3A8080", "EMAIL": "robert.x.0.gh@example.com",
             "API_VERSION": "v6.0.0", "SCHEME": "OBP", "GRANT_VIEW_ID": "owner", "TRANSACTION_REQUEST_TYPE": "SANDBOX_TAN",
             **state.get("ids", {})}
    # The older build writes the list, so that both builds get exactly the same requests.
    try:
        with open(args.requests) as f:
            requests = json.load(f)
    except FileNotFoundError:
        requests = write_requests(base, admin)
        with open(args.requests, "w") as f:
            json.dump(requests, f)
    # To store data the examples are enough, and a request that failed is sent again, since what it
    # needs may exist by now.
    if args.populate:
        requests = [r for r in requests if r["verb"] != "DELETE" and r["key"].endswith("[example]")]
    answers, lost, made, stored = {}, False, {}, False

    def send(r):
        ids = {**made, **known}
        path, payload = filled(r["template"], ids), with_known_ids(r["body"], ids, state)
        status, body = call(base, r["verb"], path, payload, token=admin, timeout=90)
        # Only the owner has a view on the owner's account.
        if status >= 400 and "OBP-20017" in short(body, 500):
            status, body = call(base, r["verb"], path, payload, token=owner["token"], timeout=90)
        if 200 <= status < 300:
            harvest_created(r["template"], body, made)
        message = body.get("message", body.get("error")) if isinstance(body, dict) else (body if status >= 400 or status == 0 else None)
        code = re.search(r"OBP-\d{5}", str(message))
        answers[r["key"]] = {"status": status, "code": code.group(0) if code else None, "message": short(message, 500) if status >= 400 or status == 0 else None,
                             "shape": sorted(shape_of(body)) if 200 <= status < 300 else None}

    pending = requests
    for round_number in range(1, 4 if args.populate else 2):
        for i, r in enumerate(pending):
            if r["verb"] == "DELETE" and args.stored and not stored:
                # What was stored is compared as well, so it is written out before the first deletion.
                stored = True
                container, database = args.database.split(":")
                subprocess.run([sys.executable, os.path.join(os.path.dirname(os.path.abspath(__file__)), "dbtool.py"), "rows",
                                "--container", container, "--db", database, "--out", args.stored], check=True)
            send(r)
            if i % 100 == 99 and not lost and call(base, "GET", "/obp/v6.0.0/users/current", token=admin)[0] != 200:
                lost = True
                print(f"WRITES|{args.label}|the admin can no longer call the API after request {i + 1}: {r['key']}")
        failed = [r for r in pending if not 200 <= answers[r["key"]]["status"] < 300]
        print(f"WRITES|{args.label}|round {round_number}: {len(pending) - len(failed)} of {len(pending)} succeeded")
        if len(failed) == len(pending):
            break
        pending = failed
    statuses = {}
    for a in answers.values():
        statuses[a["status"]] = statuses.get(a["status"], 0) + 1
    print(f"WRITES|{args.label}|{len(answers)} requests, by status {dict(sorted(statuses.items()))}")
    with open(args.out, "w") as f:
        json.dump(answers, f, indent=1)
    if args.populate:
        # The reads that follow ask for what has just been stored.
        state["ids"] = {**made, **state.get("ids", {})}
        with open(args.state, "w") as f:
            json.dump(state, f)


def compare_writes(args):
    """Ids and dates differ between two runs, so of a successful answer only the fields and their types are compared."""
    with open(args.first) as f:
        old = json.load(f)
    with open(args.new) as f:
        new = json.load(f)
    found = {"SERVERERROR": [], "STATUS": [], "CODE": [], "SHAPE": [], "MESSAGE": []}
    for key in sorted(old):
        a, b = old[key], new.get(key, {"status": 0, "code": None, "message": "not sent", "shape": None})
        line = f"{key}|{a['status']} -> {b['status']}|{short(a['message'], 200)}|{short(b['message'], 300)}"
        if a["status"] != b["status"]:
            worse = (b["status"] >= 500 or b["status"] == 0) and 0 < a["status"] < 500
            found["SERVERERROR" if worse else "STATUS"].append(line)
        elif a["code"] != b["code"]:
            found["CODE"].append(line)
        elif a["shape"] != b["shape"]:
            gone, added = set(a["shape"] or []) - set(b["shape"] or []), set(b["shape"] or []) - set(a["shape"] or [])
            found["SHAPE"].append(f"{key}|only older {sorted(gone)[:8]}|only newer {sorted(added)[:8]}")
        elif a["message"] != b["message"]:
            found["MESSAGE"].append(line)
    summary = f"WRITECOMPARE|{len(old)} requests: " + ", ".join(f"{len(v)} {k}" for k, v in found.items())
    lines = [summary] + [f"{kind}|{line}" for kind, entries in found.items() for line in entries]
    with open(args.out, "w") as f:
        f.write("\n".join(line.replace("\n", "\\n") for line in lines) + "\n")
    print(summary)


KEYS = ["operation_id", "view_id", "abac_rule_id", "entitlement_id", "user_id", "id", "bank_id", "role", "name", "process", "title"]


def differences(a, b, path=""):
    """Yields (path, kind, a, b). kind is 'shape' for a missing field or another type, else 'value'."""
    if isinstance(a, dict) and isinstance(b, dict):
        for key in sorted(set(a) | set(b)):
            if key not in a or key not in b:
                yield f"{path}.{key}", "shape", a.get(key, "<absent>"), b.get(key, "<absent>")
            else:
                yield from differences(a[key], b[key], f"{path}.{key}")
    elif isinstance(a, list) and isinstance(b, list):
        if a != b and sorted(json.dumps(x, sort_keys=True) for x in a) == sorted(json.dumps(x, sort_keys=True) for x in b):
            yield f"{path}[]", "order", a[:5], b[:5]
            return
        for key in KEYS:
            if a and b and all(isinstance(x, dict) and isinstance(x.get(key), str) for x in a + b):
                left, right = {x[key]: x for x in a}, {x[key]: x for x in b}
                if len(left) == len(a) and len(right) == len(b):
                    for k in sorted(set(left) | set(right)):
                        if k not in left or k not in right:
                            yield f"{path}[]", "shape", k if k in left else "<absent>", k if k in right else "<absent>"
                        else:
                            yield from differences(left[k], right[k], f"{path}[]")
                    if list(left) != list(right) and set(left) == set(right):
                        yield f"{path}[]", "order", list(left)[:5], list(right)[:5]
                    return
        if len(a) != len(b):
            yield f"{path}[]", "shape", f"{len(a)} items", f"{len(b)} items"
        for x, y in zip(a, b):
            yield from differences(x, y, f"{path}[]")
    elif type(a) is not type(b) and not (isinstance(a, (int, float)) and isinstance(b, (int, float)) and not isinstance(a, bool) and not isinstance(b, bool)):
        yield path, "shape", a, b
    elif a != b:
        yield path, "value", a, b


def not_in_the_database(key, redis, status):
    """A trading offer lives in the memory of the process that made it, and a signal channel lives in
    Redis. After a restart, or after Redis was emptied, saying it is not there is the right answer."""
    gone = "/trading/offers" in key or (redis == "cold" and "/signal-channels" in key)
    return gone and 400 <= status < 500


def compare(args):
    """The older build is asked twice. What differs between those two answers changes on its own and is ignored."""
    def load(path):
        with open(path) as f:
            return json.load(f)
    failed, worse = False, 0
    before, after = load(args.checks_from), load(args.checks_to)
    broken = [n for n, r in before.items() if r["ok"] and not after.get(n, {"ok": False})["ok"]]
    not_tested = [n for n, r in before.items() if not r["ok"]]
    lines = [f"CHECKS|{len(before) - len(not_tested)} passed on the older build, {len(broken)} of those fail on the newer one, {len(not_tested)} already fail on the older one"]
    for n in broken:
        known = n in NEEDS_A_REWRITE
        lines.append(f"{'KNOWN' if known else 'BROKEN'}|{n}|{after.get(n, {}).get('detail', 'not run')}")
        failed = failed or not known
    for n in not_tested:
        lines.append(f"NOTTESTED|{n}|older build: {before[n]['detail'][:300]}|newer build ok: {after.get(n, {}).get('ok')}")

    first, second, new = load(args.first), load(args.second), load(args.new)
    counts = {"status": 0, "shape": 0, "value": 0, "order": 0, "same": 0}
    for key in sorted(set(first) | set(new)):
        if key not in first or key not in new:
            lines.append(f"ENDPOINT|{key}|only on the {'newer' if key in new else 'older'} build")
            counts["shape"] += 1
            continue
        a, b = first[key], new[key]
        repeat = second.get(key, a)
        if a["status"] != b["status"]:
            if repeat["status"] == a["status"]:
                counts["status"] += 1
                # A server error on the older build that the newer one answers is not a regression.
                repaired = a["status"] >= 500 and b["status"] < 300
                elsewhere = not_in_the_database(key, args.redis, b["status"])
                worse += not (repaired or elsewhere)
                label = "REPAIRED" if repaired else "NOTINDB" if elsewhere else "STATUS"
                lines.append(f"{label}|{key}|{a['status']} -> {b['status']}|{short(a['body'], 160)}|{short(b['body'], 240)}")
            continue
        unstable = {d[0] for d in differences(a["body"], repeat["body"])}
        found = {}
        for path, kind, x, y in differences(a["body"], b["body"]):
            if any(path == u or path.startswith(u + ".") or path.startswith(u + "[") for u in unstable):
                continue
            entry = found.setdefault((path, kind), [0, x, y])
            entry[0] += 1
        if not found:
            counts["same"] += 1
        for kind in {k for _, k in found}:
            counts[kind] += 1
        for (path, kind), (n, x, y) in sorted(found.items(), key=lambda i: i[0][1])[:12]:
            lines.append(f"{kind.upper()}|{key}|{path or '.'} ({n}x)|{short(x, 160)}|{short(y, 160)}")
    lines.insert(1, f"ANSWERS|{len(first)} compared: {counts['same']} the same, status differs in {counts['status']}, shape in {counts['shape']}, values in {counts['value']}, order in {counts['order']}")
    text = "\n".join(line.replace("\n", "\\n") for line in lines)
    with open(args.out, "w") as f:
        f.write(text + "\n")
    print(text)
    sys.exit(1 if failed or worse else 0)


parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
sub = parser.add_subparsers(required=True)
for name, function, options in [
    ("seed", seed, ["base", "state", "sandbox", "consumer-key", "admin-password"]),
    ("checks", checks, ["base", "state", "label", "out"]),
    ("snapshot", snapshot, ["base", "state", "label", "out"]),
    ("compare", compare, ["checks-from", "checks-to", "first", "second", "new", "redis", "out"]),
    ("writes", writes, ["base", "state", "label", "requests", "out"]),
    ("compare-writes", compare_writes, ["first", "new", "out"]),
    ("connector", connector, ["base", "state", "label", "out"]),
    ("compare-connector", compare_connector, ["first", "new", "out"]),
    ("connector-replies", connector_replies, ["base", "state", "label", "examples", "out"]),
    ("compare-replies", compare_replies, ["first", "new", "out"]),
    ("akka", akka, ["base", "state", "label", "out"]),
    ("account-lists", account_lists, ["base", "state", "label", "out"]),
    ("flows", flows, ["base", "state", "label", "sandbox", "database", "out"]),
    ("stored-code", stored_code, ["base", "state", "label", "out"]),
    ("consent", consent, ["base", "state", "label"]),
    ("rolling", rolling, ["old", "new", "first", "state", "out"]),
    ("grpc", grpc_calls, ["base", "target", "protos", "state", "label", "out"]),
    ("compare-calls", compare_calls, ["kind", "first", "new", "out"]),
    ("webhooks", webhooks, ["base", "port", "state", "label", "out"]),
    ("searches", searches, ["base", "port", "elastic", "state", "label", "out"]),
]:
    p = sub.add_parser(name)
    p.set_defaults(run=function)
    for option in options:
        p.add_argument(f"--{option}", required=True)
    if name == "connector-replies":
        p.add_argument("--broker", help="the port of a RabbitMQ on this machine, to use its connector")
        p.add_argument("--messages", help="with --broker, where to write the messages the connector sends")
    if name == "stored-code":
        p.add_argument("--connector", help="Connector.scala of the older build, for the names of the methods")
    if name == "writes":
        p.add_argument("--populate", action="store_true", help="only store data, for the reads that follow")
        p.add_argument("--database", help="container:database, for --stored")
        p.add_argument("--stored", help="file for the rows of the database before the first deletion")
arguments = parser.parse_args()
arguments.run(arguments)
