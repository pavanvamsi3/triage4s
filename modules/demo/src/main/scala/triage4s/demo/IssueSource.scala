package triage4s.demo

import triage4s.*
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import java.util.concurrent.TimeoutException
import scala.util.control.NonFatal
import upickle.core.{ArrVisitor, ObjVisitor, Visitor, StringVisitor}

/** Offline provider normalization milestone. No configured source, HTTP transport, credentials or persistence
  * changes. RunService already accepts a read-only load function; reuse that shape instead of wrapping it.
  */
private[demo] object IssueSource:
  type Load = (String, Int) => Either[String, Vector[Issue]]
  final case class Response(status: Int, headers: Map[String, String], body: Array[Byte])

  private val MaxPageSize = 30
  private val MaxPages = 3
  private val MaxBytes = 4 * 1024 * 1024
  private val MaxDepth = 32
  private val MaxTokenLength = 2048

  /** Public gitlab.com project path; future instance/identity configuration belongs in the source design. */
  def gitlab(project: String, fetch: (String, Int) => Response, now: () => Instant): Load =
    (state, pages) =>
      if project == null || project.length > 512 ||
        !project.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,99}(/[A-Za-z0-9_-][A-Za-z0-9_.-]{0,99})+")
      then Left("Invalid GitLab project identity.")
      else
        val prefix = s"https://gitlab.com/$project/-/issues/"
        collect("GitLab", state, pages, 1, now) { (page, retrievedAt) =>
          val response = fetch(if state == "open" then "opened" else "closed", page)
          val json = decode(response, "GitLab")
          val items = rows(json).map { entry =>
            val iid = entry("iid").num
            require(iid > 0 && iid <= Int.MaxValue && iid == iid.toInt.toDouble)
            val localId = iid.toInt.toString
            require(entry.obj.get("confidential").contains(ujson.Bool(false)))
            val sourceState = entry("state").str match
              case "opened" => "open"
              case "closed" => "closed"
              case _        => throw new IllegalArgumentException
            require(entry("web_url").str == prefix + localId)
            normalized(
              s"gitlab:gitlab.com/$project#$localId",
              entry("title").str,
              optionalText(entry, "description"),
              prefix + localId,
              sourceState,
              labels(entry),
              retrievedAt
            )
          }
          // A missing header is safe only for a short page. A full page may have omitted continuation metadata.
          val nextHeaders = response.headers.toVector.filter(_._1.equalsIgnoreCase("x-next-page")).map(_._2)
          require(nextHeaders.size <= 1)
          val next = nextHeaders.headOption match
            case Some("")    => None
            case Some(value) =>
              require(value == (page + 1).toString)
              Some(page + 1)
            case None =>
              require(items.size < MaxPageSize)
              None
          (items, next)
        }

  /** Jira Cloud: immutable numeric issue id is the identifier; current issue key is only the display URL. */
  def jira(tenant: String, fetch: (String, Option[String]) => Response, now: () => Instant): Load =
    (state, pages) =>
      if tenant == null || tenant.length > 77 ||
        !tenant.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.atlassian\\.net")
      then Left("Invalid Jira Cloud tenant identity.")
      else
        collect("Jira", state, pages, Option.empty[String], now) { (cursor, retrievedAt) =>
          val json = decode(fetch(state, cursor), "Jira")
          val items = rows(json("issues")).map { entry =>
            val id = entry("id").str
            val key = entry("key").str
            require(id.matches("[1-9][0-9]{0,29}") && key.matches("[A-Z][A-Z0-9_]{0,99}-[1-9][0-9]{0,19}"))
            val fields = entry("fields")
            val sourceState = fields("status")("statusCategory")("key").str match
              case "new" | "indeterminate" => "open"
              case "done"                  => "closed"
              case _                       => throw new IllegalArgumentException
            normalized(
              s"jira:$tenant:$id",
              fields("summary").str,
              fields.obj.get("description").filterNot(_.isNull).map(adf).getOrElse(""),
              s"https://$tenant/browse/$key",
              sourceState,
              labels(fields),
              retrievedAt
            )
          }
          val next = json.obj.get("nextPageToken").filterNot(_.isNull).map(_.str)
          val last = json("isLast").bool
          require(if last then next.isEmpty else next.exists(validToken))
          (items, if last then None else Some(next))
        }

  private def validToken(token: String): Boolean =
    token.nonEmpty && token.length <= MaxTokenLength && !token.exists(_.isControl) && validUnicode(token)

  private def rows(json: ujson.Value): Vector[ujson.Value] =
    val items = json.arr
    require(items.size <= MaxPageSize)
    items.toVector

  private def optionalText(json: ujson.Value, key: String): String =
    json.obj.get(key).filterNot(_.isNull).map(_.str).getOrElse("")

  private def labels(json: ujson.Value): Vector[String] =
    json.obj
      .get("labels")
      .filterNot(_.isNull)
      .map { value =>
        require(value.arr.size <= 100)
        value.arr.toVector.map(_.str)
      }
      .getOrElse(Vector.empty)

  // Intentionally only plain paragraphs/text/hardBreak. Reject unsupported ADF rather than silently losing content.
  private def adf(json: ujson.Value): String =
    require(json("type").str == "doc" && json("version").num == 1)
    json("content").arr
      .map { paragraph =>
        require(paragraph("type").str == "paragraph")
        paragraph.obj
          .get("content")
          .map(
            _.arr
              .map { node =>
                node("type").str match
                  case "text" =>
                    require(!node.obj.contains("content"))
                    node("text").str
                  case "hardBreak" =>
                    require(!node.obj.contains("content") && !node.obj.contains("text"))
                    "\n"
                  case _ => throw new IllegalArgumentException
              }
              .mkString
          )
          .getOrElse("")
      }
      .mkString("\n")

  private def normalized(
      id: String,
      title: String,
      body: String,
      url: String,
      state: String,
      labels: Vector[String],
      retrievedAt: String
  ): Issue =
    val input = TriageInput(id, title, body)
    require(title.trim.nonEmpty && Validation.validateInput(input).isRight)
    require(validUnicode(title) && validUnicode(body))
    require(labels.size <= 100 && labels.distinct.size == labels.size)
    require(labels.forall(label => label.trim.nonEmpty && label.length <= 100 && validUnicode(label)))
    Issue(input, url, state, labels, retrievedAt, Issue.hashInput(input))

  private def validUnicode(value: String): Boolean =
    UTF_8.newEncoder().canEncode(value)

  private class PublicFailure(val text: String) extends RuntimeException

  private def decode(response: Response, provider: String): ujson.Value =
    response.status match
      case 200       => ()
      case 401 | 403 => throw new PublicFailure(s"$provider authentication or access denied.")
      case 429       => throw new PublicFailure(s"$provider rate limit reached; retry later.")
      case _         => throw new PublicFailure(s"$provider request failed; no data loaded.")
    if response.body.length > MaxBytes then
      throw new PublicFailure(s"$provider response exceeds the 4 MiB limit.")
    require(response.headers.size <= 100)
    require(response.headers.forall((name, value) => name.length <= 100 && value.length <= 8192))
    val text = UTF_8.newDecoder().decode(ByteBuffer.wrap(response.body)).toString
    ujson.transform(text, new StrictJson(0))

  /** Build the ordinary ujson AST with duplicate-aware object insertion. The parser provides decoded keys, so
    * literal and escaped spellings collide. Descend through the same visitor for every array/object; reject
    * excessive nesting before allocating its container. No secondary tokenizer or new dependency.
    */
  private class StrictJson(depth: Int) extends Visitor.Delegate[ujson.Value, ujson.Value](ujson.Value):
    override def visitString(value: CharSequence, index: Int): ujson.Value =
      val string = value.toString
      require(validUnicode(string))
      ujson.Str(string)

    override def visitObject(
        length: Int,
        jsonableKeys: Boolean,
        index: Int
    ): ObjVisitor[ujson.Value, ujson.Value] =
      require(jsonableKeys && depth < MaxDepth)
      new ObjVisitor[ujson.Value, ujson.Value]:
        private val output = ujson.Obj()
        private var key = ""
        private val nested = new StrictJson(depth + 1)
        def subVisitor = nested
        def visitKey(index: Int) = StringVisitor
        def visitKeyValue(value: Any): Unit =
          key = value.toString
          require(validUnicode(key) && !output.obj.contains(key))
        def visitValue(value: ujson.Value, index: Int): Unit = output(key) = value
        def visitEnd(index: Int): ujson.Value = output

    override def visitArray(length: Int, index: Int): ArrVisitor[ujson.Value, ujson.Value] =
      require(depth < MaxDepth)
      new ArrVisitor[ujson.Value, ujson.Value]:
        private val output = ujson.Arr()
        private val nested = new StrictJson(depth + 1)
        def subVisitor = nested
        def visitValue(value: ujson.Value, index: Int): Unit = output.arr += value
        def visitEnd(index: Int): ujson.Value = output

  private def collect[C](
      provider: String,
      state: String,
      pages: Int,
      first: C,
      now: () => Instant
  )(page: (C, String) => (Vector[Issue], Option[C])): Either[String, Vector[Issue]] =
    if !Set("open", "closed").contains(state) || pages < 1 || pages > MaxPages then
      Left(s"$provider selection must be open or closed and 1 to 3 pages.")
    else
      try
        val retrievedAt = now().toString
        var next = Option(first)
        var seen = Set.empty[C]
        var issues = Vector.empty[Issue]
        var count = 0
        while next.nonEmpty && count < pages do
          if Thread.currentThread().isInterrupted then throw new InterruptedException
          val cursor = next.get
          require(!seen.contains(cursor))
          seen += cursor
          val (items, following) = page(cursor, retrievedAt)
          if Thread.currentThread().isInterrupted then throw new InterruptedException
          require(items.forall(_.state == state))
          issues ++= items
          require(issues.map(_.input.id).distinct.size == issues.size)
          require(issues.map(_.url).distinct.size == issues.size)
          require(following.forall(value => !seen.contains(value)))
          next = following
          count += 1
        Right(issues)
      catch
        case _: InterruptedException =>
          Thread.currentThread().interrupt()
          Left(s"$provider request interrupted; no data loaded.")
        case f: PublicFailure                              => Left(f.text)
        case _: TimeoutException | _: HttpTimeoutException => Left(s"$provider request timed out.")
        case NonFatal(_)                                   =>
          Left(s"$provider returned an invalid response or transport failed; no data loaded.")
