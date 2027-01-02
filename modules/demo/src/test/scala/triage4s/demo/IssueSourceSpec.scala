package triage4s.demo

import java.net.http.HttpRequest
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.TimeoutException
import org.scalatest.funsuite.AnyFunSuite
import scala.jdk.CollectionConverters.*
import scala.util.{Random, Using}
import triage4s.*

class IssueSourceSpec extends AnyFunSuite:
  private val timestamp = "2026-01-01T00:00:00Z"

  private def gitHubEntry(number: Int, state: String = "open", title: String = "CLI", body: String = "Body") =
    ujson.Obj(
      "number" -> number,
      "title" -> title,
      "body" -> body,
      "html_url" -> s"https://github.com/${GitHubSource.Repository}/issues/$number",
      "state" -> state,
      "labels" -> ujson.Arr(ujson.Obj("name" -> "synthetic"))
    )

  private def response(json: ujson.Value): GitHubSource.Response =
    GitHubSource.Response(200, Map.empty, json.render().getBytes(UTF_8))

  private def githubLoad(source: GitHubSource): IssueSource.Load = source.load

  private def compareContent(value: Either[String, Vector[Issue]]): Either[String, Vector[Issue]] =
    value.map(_.map(_.copy(retrievedAt = timestamp)))

  test("GitHub adapter preserves GET request sequence, bounds, authorization, filtering and normalized data"):
    var requests = Vector.empty[HttpRequest]
    val github = new GitHubSource(
      Some("fixture-token"),
      req =>
        requests :+= req
        val page = requests.size
        val pr = gitHubEntry(100 + page, "closed")
        pr("pull_request") = ujson.Obj()
        response(ujson.Arr(gitHubEntry(page, "closed"), pr))
    )
    val source: IssueSource.Load = githubLoad(github)
    val issues = source("closed", 3).toOption.get
    assert(issues.map(_.input.id) == Vector("1", "2", "3"))
    assert(issues.forall(i => i.hash == Issue.hashInput(i.input) && i.labels == Vector("synthetic")))
    assert(requests.size == 3)
    requests.zipWithIndex.foreach { (req, i) =>
      assert(req.method() == "GET")
      assert(
        req.uri().toString ==
          s"https://api.github.com/repos/${GitHubSource.Repository}/issues?state=closed&per_page=30&page=${i + 1}"
      )
      assert(req.timeout().get() == GitHubSource.Timeout)
      assert(req.headers().firstValue("Authorization").get() == "Bearer fixture-token")
    }

  test("invalid inputs and malformed GitHub data retain existing fail-closed behavior"):
    var calls = 0
    val source = githubLoad(
      new GitHubSource(
        None,
        _ =>
          calls += 1
          response(ujson.Arr())
      )
    )
    for state <- Vector("", "all", "OPEN", "open&x=y", " open", "closed\n") do assert(source(state, 1).isLeft)
    for pages <- Vector(Int.MinValue, -1, 0, 4, Int.MaxValue) do assert(source("open", pages).isLeft)
    assert(calls == 0)

    val invalidBodies = Vector(
      "[".getBytes(UTF_8),
      "{}".getBytes(UTF_8),
      ujson.Arr(gitHubEntry(1), gitHubEntry(1)).render().getBytes(UTF_8),
      ujson.Arr(gitHubEntry(1, "closed")).render().getBytes(UTF_8),
      new Array[Byte](GitHubSource.MaxResponseBytes + 1)
    )
    invalidBodies.foreach { bytes =>
      val adapter =
        githubLoad(new GitHubSource(None, _ => GitHubSource.Response(200, Map.empty, bytes)))
      assert(adapter("open", 1).isLeft)
    }

  test("no fallback, no extra retries and no credential/body leak after a GitHub page failure"):
    val canary = "synthetic-private-marker"
    for status <- Vector(301, 401, 403, 404, 429, 500) do
      var calls = 0
      val source = githubLoad(
        new GitHubSource(
          Some(canary),
          _ =>
            calls += 1
            if calls == 1 then response(ujson.Arr(gitHubEntry(1)))
            else GitHubSource.Response(status, Map("X-RateLimit-Reset" -> canary), canary.getBytes(UTF_8))
        )
      )
      val error = source("open", 3).left.toOption.get
      assert(calls == 2)
      assert(!error.contains(canary))
    val timeout = githubLoad(new GitHubSource(None, _ => throw new TimeoutException(canary)))
    val error = timeout("open", 3).left.toOption.get
    assert(error.contains("timed out") && !error.contains(canary))
    var count = 0
    val duplicate = githubLoad(
      new GitHubSource(
        None,
        _ =>
          count += 1
          response(ujson.Arr(gitHubEntry(1)))
      )
    )
    assert(duplicate("open", 2).isLeft && count == 2)

  test("seeded direct and adapted GitHub content agrees for 250 synthetic request schedules"):
    val rng = new Random(1032027L)
    for i <- 0 until 250 do
      withClue(s"seed=1032027 case=$i: ") {
        val pages = 1 + rng.nextInt(3)
        val state = if rng.nextBoolean() then "open" else "closed"
        val payloads = Vector.tabulate(pages) { page =>
          val n = rng.nextInt(5)
          val rows = Vector.tabulate(n) { index =>
            val number = page * 30 + index + 1
            val item = gitHubEntry(number, state, s"Title ${rng.nextInt()} 😀", s"Source\n${rng.nextInt()}")
            if rng.nextBoolean() then item("pull_request") = ujson.Obj()
            item
          }
          response(ujson.Arr.from(rows))
        }
        def make(): GitHubSource =
          var page = 0
          new GitHubSource(
            None,
            req =>
              assert(req.headers().firstValue("Authorization").isEmpty)
              val value = payloads(page)
              page += 1
              value
          )
        val direct = compareContent(make().load(state, pages))
        val adapted = compareContent(githubLoad(make())(state, pages))
        assert(direct == adapted)
      }

  private def fixture(name: String): ujson.Value =
    Using.resource(getClass.getResourceAsStream(s"/issue-source-fixtures/$name")) { stream =>
      ujson.read(stream.readAllBytes())
    }

  private val now = () => Instant.parse(timestamp)
  private val project = "team/sample"
  private val tenant = "sample.atlassian.net"
  private def reply(json: ujson.Value, headers: Map[String, String] = Map.empty) =
    IssueSource.Response(200, headers, json.render().getBytes(UTF_8))
  private def gitlabEntry(n: Int, state: String = "opened") =
    ujson.Obj(
      "iid" -> n,
      "title" -> s"CLI $n 😀",
      "description" -> "Body\nUnicode 😀",
      "state" -> state,
      "confidential" -> false,
      "labels" -> ujson.Arr("bug"),
      "web_url" -> s"https://gitlab.com/$project/-/issues/$n"
    )
  private def jiraEntry(n: Int, key: String = "DEMO-7", status: String = "indeterminate") =
    ujson.Obj(
      "id" -> n.toString,
      "key" -> key,
      "fields" -> ujson.Obj(
        "summary" -> "CLI 😀",
        "description" -> ujson.Obj(
          "type" -> "doc",
          "version" -> 1,
          "content" -> ujson.Arr(
            ujson.Obj(
              "type" -> "paragraph",
              "content" -> ujson.Arr(ujson.Obj("type" -> "text", "text" -> "Body 😀"))
            )
          )
        ),
        "status" -> ujson.Obj("statusCategory" -> ujson.Obj("key" -> status)),
        "labels" -> ujson.Arr("bug")
      )
    )
  private def jiraPage(items: Vector[ujson.Value], next: Option[String] = None) =
    val obj = ujson.Obj("issues" -> ujson.Arr.from(items), "isLast" -> next.isEmpty)
    next.foreach(token => obj("nextPageToken") = token)
    obj

  test("actual offline GitLab and Jira normalizers preserve content, source identity, labels and hashes"):
    val gitlab = IssueSource.gitlab(
      project,
      (state, _) =>
        reply(ujson.Arr.from(fixture("gitlab-synthetic.json").arr.filter(_("state").str == state))),
      now
    )
    val jira = IssueSource.jira(
      tenant,
      (state, _) =>
        reply(
          jiraPage(
            fixture("jira-synthetic.json")("issues").arr.toVector.filter(i =>
              (i("fields")("status")("statusCategory")("key").str == "done") == (state == "closed")
            )
          )
        ),
      now
    )
    val opened = Vector(gitlab, jira).map(_("open", 1).toOption.get.head)
    assert(
      opened.map(_.input.id) == Vector("gitlab:gitlab.com/team/sample#7", "jira:sample.atlassian.net:10007")
    )
    assert(opened.map(_.input.title).distinct == Vector("Synthetic CLI crash"))
    assert(opened.map(_.input.body).distinct == Vector("Launcher fails.\nUnicode 😀"))
    assert(opened.map(_.hash).distinct.size == 2)
    assert(opened.forall(i => i.hash == Issue.hashInput(i.input) && i.labels == Vector("bug", "synthetic")))
    Vector(gitlab, jira).foreach { source =>
      val closed = source("closed", 3).toOption.get
      assert(closed.size == 1 && closed.head.input.body.isEmpty && closed.head.labels.isEmpty)
      assert(source("open", 1) == source("open", 1))
      assert(source("all", 1).isLeft && source("open", 4).isLeft)
    }

  test(
    "GitLab numbered continuation preserves provider order, caps pages, rejects duplicates and bad continuations"
  ):
    var calls = Vector.empty[(String, Int)]
    val source = IssueSource.gitlab(
      project,
      (state, page) =>
        calls :+= (state, page)
        reply(
          ujson.Arr(gitlabEntry(9 - page)),
          Map("X-NeXt-PaGe" -> (if page == 3 then "" else (page + 1).toString))
        )
      ,
      now
    )
    assert(source("open", 2).toOption.get.map(_.input.id.takeRight(1)) == Vector("8", "7"))
    assert(calls == Vector("opened" -> 1, "opened" -> 2))
    calls = Vector.empty
    assert(source("open", 3).toOption.get.size == 3 && calls.size == 3)
    for header <- Vector("1", "3", "2?secret=sentinel", " 2") do
      assert(
        IssueSource
          .gitlab(project, (_, _) => reply(ujson.Arr(gitlabEntry(1)), Map("x-next-page" -> header)), now)(
            "open",
            3
          )
          .isLeft
      )
    assert(
      IssueSource
        .gitlab(project, (_, _) => reply(ujson.Arr.from((1 to 30).map(gitlabEntry(_)))), now)("open", 3)
        .isLeft
    )
    val duplicate = IssueSource.gitlab(
      project,
      (_, page) => reply(ujson.Arr(gitlabEntry(1)), Map("x-next-page" -> (if page == 1 then "2" else ""))),
      now
    )
    assert(duplicate("open", 2).isLeft)

  test("Jira opaque continuation preserves order and immutable IDs, refuses cycles and duplicate records"):
    var seen = Vector.empty[Option[String]]
    val source = IssueSource.jira(
      tenant,
      (_, cursor) =>
        seen :+= cursor
        if cursor.isEmpty then reply(jiraPage(Vector(jiraEntry(8)), Some("opaque+/=")))
        else reply(jiraPage(Vector(jiraEntry(3, "DEMO-3"))))
      ,
      now
    )
    val result = source("open", 3).toOption.get
    assert(seen == Vector(None, Some("opaque+/=")))
    assert(result.map(_.input.id.takeRight(1)) == Vector("8", "3"))
    val moved = IssueSource.jira(tenant, (_, _) => reply(jiraPage(Vector(jiraEntry(8, "NEW-99")))), now)
    assert(moved("open", 1).toOption.get.head.input.id == result.head.input.id)
    assert(moved("open", 1).toOption.get.head.hash == result.head.hash)
    assert(moved("open", 1).toOption.get.head.url != result.head.url)
    val dup = IssueSource.jira(
      tenant,
      (_, cursor) => reply(jiraPage(Vector(jiraEntry(8)), if cursor.isEmpty then Some("opaque") else None)),
      now
    )
    assert(dup("open", 3).isLeft)
    val cycle = IssueSource.jira(
      tenant,
      (_, cursor) => reply(jiraPage(Vector(jiraEntry(if cursor.isEmpty then 8 else 9)), Some("opaque"))),
      now
    )
    assert(cycle("open", 3).isLeft)
    val repeatedKey = jiraPage(Vector(jiraEntry(1), jiraEntry(2)))
    assert(IssueSource.jira(tenant, (_, _) => reply(repeatedKey), now)("open", 1).isLeft)
    val bad = jiraPage(Vector(jiraEntry(1)), Some("opaque")); bad("isLast") = true
    assert(IssueSource.jira(tenant, (_, _) => reply(bad), now)("open", 1).isLeft)

  test("optional fields are empty, unsupported states/types and invalid UTF-8 fail closed"):
    val g = gitlabEntry(7); g.obj.remove("description"); g.obj.remove("labels")
    val j = jiraEntry(7); j("fields").obj.remove("description"); j("fields").obj.remove("labels")
    assert(
      IssueSource
        .gitlab(project, (_, _) => reply(ujson.Arr(g)), now)("open", 1)
        .toOption
        .get
        .head
        .input
        .body
        .isEmpty
    )
    assert(
      IssueSource
        .jira(tenant, (_, _) => reply(jiraPage(Vector(j))), now)("open", 1)
        .toOption
        .get
        .head
        .labels
        .isEmpty
    )
    val gInvalid = gitlabEntry(7, "unknown")
    val confidential = gitlabEntry(8); confidential("confidential") = true
    val missingConfidential = gitlabEntry(13); missingConfidential.obj.remove("confidential")
    val nullConfidential = gitlabEntry(14); nullConfidential("confidential") = ujson.Null
    val stringConfidential = gitlabEntry(15); stringConfidential("confidential") = "false"
    val impersonator = gitlabEntry(9);
    impersonator("web_url") = "https://gitlab.com.evil.invalid/team/sample/-/issues/9"
    val wrongDescription = gitlabEntry(10); wrongDescription("description") = ujson.Num(1)
    val wrongLabels = gitlabEntry(11); wrongLabels("labels") = ujson.Arr("bug", "bug")
    val oversized = gitlabEntry(12); oversized("description") = "x" * 20001
    for item <- Vector(
        gInvalid,
        confidential,
        missingConfidential,
        nullConfidential,
        stringConfidential,
        impersonator,
        wrongDescription,
        wrongLabels,
        oversized
      )
    do assert(IssueSource.gitlab(project, (_, _) => reply(ujson.Arr(item)), now)("open", 1).isLeft)
    val invalidAdf = jiraEntry(7); invalidAdf("fields")("description")("content")(0)("type") = "table"
    val invalidJiraState = jiraEntry(7, status = "unknown")
    val malformedKey = jiraEntry(7, "../x")
    for item <- Vector(invalidAdf, invalidJiraState, malformedKey) do
      assert(IssueSource.jira(tenant, (_, _) => reply(jiraPage(Vector(item))), now)("open", 1).isLeft)
    for bytes <- Vector(
        Array(0xc3.toByte, 0x28.toByte),
        "[".getBytes(UTF_8),
        new Array[Byte](GitHubSource.MaxResponseBytes + 1),
        ("[" * 100 + "]" * 100).getBytes(UTF_8)
      )
    do
      val r = IssueSource.Response(200, Map.empty, bytes)
      assert(IssueSource.gitlab(project, (_, _) => r, now)("open", 1).isLeft)
      assert(IssueSource.jira(tenant, (_, _) => r, now)("open", 1).isLeft)

  test("mock auth, rate-limit, transport timeout and interruption fail whole batch without secrets"):
    val canary = "fixture-secret-marker"
    for status <- Vector(301, 401, 403, 404, 429, 500) do
      var gCalls = 0
      val g = IssueSource.gitlab(
        project,
        (_, page) =>
          gCalls += 1
          if page == 1 then reply(ujson.Arr(gitlabEntry(1)), Map("x-next-page" -> "2"))
          else IssueSource.Response(status, Map("Retry-After" -> canary), canary.getBytes(UTF_8))
        ,
        now
      )
      val error = g("open", 3).left.toOption.get
      assert(gCalls == 2 && !error.contains(canary))
      var jCalls = 0
      val j = IssueSource.jira(
        tenant,
        (_, cursor) =>
          jCalls += 1
          if cursor.isEmpty then reply(jiraPage(Vector(jiraEntry(1)), Some("cursor-secret")))
          else IssueSource.Response(status, Map.empty, canary.getBytes(UTF_8))
        ,
        now
      )
      val jiraError = j("open", 3).left.toOption.get
      assert(jCalls == 2 && !jiraError.contains(canary) && !jiraError.contains("cursor-secret"))
    val timeout = IssueSource.gitlab(project, (_, _) => throw new TimeoutException(canary), now)
    val error = timeout("open", 1).left.toOption.get
    assert(error.contains("timed out") && !error.contains(canary))
    val interrupted = IssueSource.jira(tenant, (_, _) => throw new InterruptedException(canary), now)
    try
      val e = interrupted("open", 1).left.toOption.get
      assert(e.contains("interrupted") && !e.contains(canary) && Thread.currentThread().isInterrupted)
    finally Thread.interrupted()
    var calls = 0
    val invalid =
      IssueSource.gitlab("evil.invalid?query=secret", (_, _) => { calls += 1; fail("must not fetch") }, now)
    val invalidJira = IssueSource.jira("evil.invalid", (_, _) => { calls += 1; fail("must not fetch") }, now)
    assert(invalid("open", 1).isLeft && invalidJira("open", 1).isLeft && calls == 0)

  test("duplicate decoded JSON keys and invalid individual Unicode strings are refused"):
    val item = gitlabEntry(1)
    val normal = item.render()
    def git(raw: String) = IssueSource.gitlab(
      project,
      (_, _) => IssueSource.Response(200, Map.empty, raw.getBytes(UTF_8)),
      now
    )("open", 1)
    for key <- Vector("confidential", "confiden" + "\\u0074ial") do
      val raw = "[" + normal.dropRight(1) + ",\"confidential\":true,\"" + key + "\":false}]"
      assert(git(raw).isLeft)
    assert(git("[" + normal.dropRight(1) + ",\"iid\":2}]").isLeft)
    assert(git("[" + normal.dropRight(1) + ",\"title\":\"second\"}]").isLeft)
    assert(
      git(
        "[" + normal.replace("\"state\":\"opened\"", "\"state\":\"closed\",\"state\":\"opened\"") + "]"
      ).isLeft
    )
    val jira = jiraPage(Vector(jiraEntry(1))).render()
    def jiraRaw(raw: String) = IssueSource.jira(
      tenant,
      (_, _) => IssueSource.Response(200, Map.empty, raw.getBytes(UTF_8)),
      now
    )("open", 1)
    assert(jiraRaw(jira.replace("\"summary\":", "\"summary\":\"first\",\"summ" + "\\u0061ry\":")).isLeft)
    val j = jiraEntry(1)
    j("fields")("description")("content")(0)("content") = ujson.Arr(
      ujson.Obj("type" -> "text", "text" -> "HIGH_MARKER"),
      ujson.Obj("type" -> "text", "text" -> "LOW_MARKER")
    )
    val invalidNodes =
      jiraPage(Vector(j)).render().replace("HIGH_MARKER", "\\ud800").replace("LOW_MARKER", "\\udc00")
    assert(jiraRaw(invalidNodes).isLeft)
    // A reused key in a different object is valid; duplicate detection is scoped per object.
    assert(git(ujson.Arr(gitlabEntry(1), gitlabEntry(2)).render()).toOption.get.size == 2)

  test("oversized identity, header metadata and label arrays fail before costly traversal"):
    var calls = 0
    val giantProject = "a/" * 100000 + "end"
    for project <- Vector(giantProject, null) do
      val g = IssueSource.gitlab(project, (_, _) => { calls += 1; fail("must not fetch") }, now)
      assert(g("open", 1).isLeft)
    for identity <- Vector("a" * 100000 + ".atlassian.net", null) do
      val j = IssueSource.jira(identity, (_, _) => { calls += 1; fail("must not fetch") }, now)
      assert(j("open", 1).isLeft)
    assert(calls == 0)
    val tooManyHeaders = (1 to 101).map(i => s"x-$i" -> "v").toMap
    val hugeHeader = Map("x-next-page" -> ("a" * 8193))
    for headers <- Vector(tooManyHeaders, hugeHeader) do
      assert(
        IssueSource
          .gitlab(project, (_, _) => reply(ujson.Arr(gitlabEntry(1)), headers), now)("open", 1)
          .isLeft
      )
    val labels = gitlabEntry(1)
    labels("labels") = ujson.Arr.from((1 to 101).map(_.toString))
    assert(IssueSource.gitlab(project, (_, _) => reply(ujson.Arr(labels)), now)("open", 1).isLeft)

  test("three-page budgets and generated provider pages retain exact ordered unique content"):
    val rng = new Random(20270102L)
    for iteration <- 0 until 100 do
      val ids = rng.shuffle((1 to 90).toList).toVector
      val groups = ids.grouped(30).toVector
      var gitCalls = Vector.empty[Int]
      val git = IssueSource.gitlab(
        project,
        (_, page) =>
          gitCalls :+= page
          reply(
            ujson.Arr.from(groups(page - 1).map(gitlabEntry(_))),
            Map("x-next-page" -> (page + 1).toString)
          )
        ,
        now
      )
      val gitItems = git("open", 3).toOption.get
      assert(gitCalls == Vector(1, 2, 3))
      assert(gitItems.map(_.input.id.split("#").last.toInt) == ids)
      assert(gitItems.forall(i => i.hash == Issue.hashInput(i.input)))
      var jiraCalls = 0
      val jira = IssueSource.jira(
        tenant,
        (_, cursor) =>
          assert(cursor == Option.when(jiraCalls > 0)(jiraCalls.toString))
          val page = groups(jiraCalls)
          jiraCalls += 1
          reply(jiraPage(page.map(n => jiraEntry(n, s"DEMO-$n")), Some(jiraCalls.toString)))
        ,
        now
      )
      val jiraItems = jira("open", 3).toOption.get
      assert(jiraCalls == 3)
      assert(jiraItems.map(_.input.id.split(":").last.toInt) == ids)
      assert(jiraItems.forall(i => i.hash == Issue.hashInput(i.input)))
    assert(
      IssueSource
        .gitlab(project, (_, _) => reply(ujson.Arr.from((1 to 31).map(gitlabEntry(_)))), now)("open", 1)
        .isLeft
    )
    assert(
      IssueSource
        .jira(tenant, (_, _) => reply(jiraPage((1 to 31).map(n => jiraEntry(n, s"DEMO-$n")).toVector)), now)(
          "open",
          1
        )
        .isLeft
    )

  test("ADF supported text subset preserves line breaks, while foreign nodes and malformed Unicode fail"):
    val j = jiraEntry(1)
    j("fields")("description") = ujson.Obj(
      "type" -> "doc",
      "version" -> 1,
      "content" -> ujson.Arr(
        ujson.Obj(
          "type" -> "paragraph",
          "content" -> ujson.Arr(
            ujson.Obj("type" -> "text", "text" -> "A 😀"),
            ujson.Obj("type" -> "hardBreak"),
            ujson.Obj("type" -> "text", "text" -> "B")
          )
        ),
        ujson.Obj("type" -> "paragraph")
      )
    )
    val good =
      IssueSource.jira(tenant, (_, _) => reply(jiraPage(Vector(j))), now)("open", 1).toOption.get.head
    assert(good.input.body == "A 😀\nB\n")
    j("fields")("description")("content")(0)("content")(0)("content") =
      ujson.Arr(ujson.Obj("type" -> "mention"))
    assert(IssueSource.jira(tenant, (_, _) => reply(jiraPage(Vector(j))), now)("open", 1).isLeft)
    val invalidUnicode = gitlabEntry(1)
    invalidUnicode("title") = "INVALID_MARKER"
    val data = ujson.Arr(invalidUnicode).render().replace("INVALID_MARKER", "\\ud800").getBytes(UTF_8)
    assert(
      IssueSource.gitlab(project, (_, _) => IssueSource.Response(200, Map.empty, data), now)("open", 1).isLeft
    )

  test("offline score uses source ID and content hash but storage rejects non-GitHub replay"):
    val root = Files.createTempDirectory("triage4s-eval-source-")
    try
      val store = new SnapshotStore(root)
      val item = IssueSource
        .gitlab(project, (_, _) => reply(ujson.Arr(gitlabEntry(1))), now)("open", 1)
        .toOption
        .get
        .head
      val result = TriageResult(
        Some("bug"),
        Some("cli"),
        "Synthetic diagnosis.",
        Vector(Evidence("issueType", "title", "CLI"), Evidence("component", "title", "CLI")),
        false,
        Vector.empty
      )
      assert(Validation.validateResult(item.input, Taxonomy.copilotLens, result).isRight)
      val replay = Replay(
        1,
        timestamp,
        Taxonomy.copilotLens,
        Triage.PromptVersion,
        Vector(RecordedIssue(item, TriageResponse(result, "synthetic", None)))
      )
      val expected = Expected(
        item.input.id,
        item.hash,
        Vector(Some("bug")),
        Vector(Some("cli")),
        false,
        "heldout",
        "fixture reviewer"
      )
      assert(
        Evaluation
          .score(replay, Vector(expected), "heldout")
          .toOption
          .get("exactMatch")("fraction")
          .num == 1.0
      )
      assert(Evaluation.score(replay, Vector(expected.copy(inputHash = "wrong")), "heldout").isLeft)
      assert(store.saveReplay(replay).isLeft && store.loadReplay(Taxonomy.copilotLens).isLeft)
    finally Files.delete(root)

  test("new offline data valid for classifier input, but snapshot/replay identity remains GitHub only"):
    val root = Files.createTempDirectory("triage4s-source-contract-")
    try
      val store = new SnapshotStore(root)
      val gitlab = IssueSource.gitlab(project, (_, _) => reply(ujson.Arr(gitlabEntry(1))), now)
      val jira = IssueSource.jira(tenant, (_, _) => reply(jiraPage(Vector(jiraEntry(1)))), now)
      for source <- Vector(gitlab, jira) do
        val item = source("open", 1).toOption.get.head
        assert(Validation.validateInput(item.input).isRight)
        val service =
          new RunService(source, store, () => fail("No model or provider construction"), Taxonomy.copilotLens)
        try
          val loaded = service.load("live", "open", 1).toOption.get
          assert(loaded("issues")(0)("input")("id").str == item.input.id)
          assert(loaded("notice").str.contains("GitHub"))
          assert(
            service.saveSnapshot().isLeft && service.start(Vector(item.input.id), consent = false).isLeft
          )
        finally service.close()
      assert(store.loadIssues().isLeft)
    finally
      val walk = Files.walk(root)
      try walk.iterator().asScala.toVector.sortBy(_.getNameCount).reverse.foreach(Files.delete)
      finally walk.close()
