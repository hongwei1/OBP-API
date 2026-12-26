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
import argparse, base64, concurrent.futures, hashlib, hmac, http.server, importlib, json, queue, re, sys, tempfile, threading, time, urllib.error, urllib.parse, urllib.request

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
VOLATILE = re.compile(r"correlation_?id|session_?id|request_?id|timestamp|_?date$|time$|secret|token|jwt|challenge|hashed|answer", re.I)


def normalised(value):
    if isinstance(value, dict):
        return {k: "<volatile>" if VOLATILE.search(k) else normalised(v) for k, v in value.items()}
    if isinstance(value, list):
        return [normalised(v) for v in value]
    if isinstance(value, str):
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
    answers, lost, made = {}, False, {}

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
    if name == "writes":
        p.add_argument("--populate", action="store_true", help="only store data, for the reads that follow")
arguments = parser.parse_args()
arguments.run(arguments)
