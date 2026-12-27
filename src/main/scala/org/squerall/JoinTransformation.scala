package org.squerall

/** Transformations of one side of the join between two stars, whose names have no question mark */
case class JoinTransformation(left: String, right: String, onLeft: Boolean, transformations: Seq[Transformation])

object JoinTransformation {

  private val Keyword = "TRANSFORM"

  /** Takes the TRANSFORM clause, which is not standard SPARQL, out of a query */
  def extract(query: String): (String, Seq[JoinTransformation]) = query.indexOf(Keyword) match {
    case -1 => (query, Nil)
    case start =>
      val open = start + Keyword.length
      val close = closingParenthesis(query, open)
      val clause = query.substring(open, close).trim.stripPrefix("(")
      (query.patch(start, "", close + 1 - start), clause.split("&&").toSeq.map(parse))
  }

  /** Stops at the parenthesis closing TRANSFORM, others may follow, e.g. ORDER BY DESC(?x) */
  private def closingParenthesis(query: String, from: Int): Int = {
    var depth = 0
    val end = query.indexWhere(c => {
      if (c == '(') depth += 1 else if (c == ')') depth -= 1
      c == ')' && depth == 0
    }, from)
    if (end == -1) throw new SquerallException(s"$Keyword clause has unbalanced parentheses")
    end
  }

  /** E.g. ?author?book.r.toInt.scl(+61) */
  private def parse(text: String): JoinTransformation = text.trim.split("\\.", 3) match {
    case Array(variables, side@("l" | "r"), functions) if variables.count(_ == '?') == 2 =>
      val Array(left, right) = variables.stripPrefix("?").split("\\?", 2)
      JoinTransformation(left, right, onLeft = side == "l", functions.split("\\.").toSeq.map(Transformation.parse))
    case _ =>
      throw new SquerallException(s"Malformed transformation '$text', expected e.g. ?author?book.l.scl(+123)")
  }
}
