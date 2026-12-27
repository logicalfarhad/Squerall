package org.squerall

/** Transformation of the values of a column. Except for ToNumber, only those of joins are transformed */
sealed trait Transformation

object Transformation {

  case object ToInt extends Transformation

  /** Gives values the type that the mappings declare. Those that do not fit it are missing */
  case class ToNumber(numberType: NumberType) extends Transformation

  case class Scale(operator: Char, operand: Int) extends Transformation

  /** Leaves the value out of the join */
  case class Skip(value: String) extends Transformation

  /** Replaces whole values */
  case class Substitute(value: String, replacement: String) extends Transformation

  /** Replaces substrings of the values */
  case class Replace(substring: String, replacement: String) extends Transformation

  case class Prefix(prefix: String) extends Transformation

  case class Postfix(postfix: String) extends Transformation

  private val FunctionNamespace = "http://users.ugent.be/~bjdmeest/function/grel.ttl#"

  private val NamesByFunction = Map(
    "scale" -> "scl",
    "substitute" -> "substit",
    "skip" -> "skp",
    "replace" -> "replc",
    "prefix" -> "prefix",
    "postfix" -> "postfix",
    "toInt" -> "toInt"
  ).map { case (function, name) => (FunctionNamespace + function) -> name }

  /** Writes a function of the mappings the way queries declare it, e.g. (grel:scale, [+61]) -> scl(+61) */
  def fromFunction(functionIri: String, parameters: Seq[String]): String = {
    val name = NamesByFunction.getOrElse(functionIri, functionIri)
    if (parameters.isEmpty) name else s"$name(${parameters.mkString(",")})"
  }

  /** Parses a single transformation, e.g. scl(+61) */
  def parse(text: String): Transformation = text.trim match {
    case "toInt" => ToInt
    case t if t.startsWith("scl") => parseScale(t)
    case t if t.startsWith("skp") => Skip(parameter(t, "skp"))
    case t if t.startsWith("substit") => (Substitute.apply _).tupled(twoParameters(t, "substit"))
    case t if t.startsWith("replc") => (Replace.apply _).tupled(twoParameters(t, "replc"))
    case t if t.startsWith("prefix") => Prefix(parameter(t, "prefix"))
    case t if t.startsWith("postfix") => Postfix(parameter(t, "postfix"))
    case t => throw new SquerallException(s"Unknown transformation: $t")
  }

  private def parseScale(text: String): Scale = {
    val param = parameter(text, "scl").stripPrefix("_")
    if (!param.matches("[+\\-*]\\s*\\d+"))
      throw new SquerallException(s"Transformation '$text' needs an operator (+, - or *) and an integer, e.g. scl(+123)")
    Scale(param.head, param.tail.trim.toInt)
  }

  private def parameter(text: String, name: String): String =
    text.stripPrefix(name).trim.stripPrefix("(").stripSuffix(")").replace("\"", "").trim

  private def twoParameters(text: String, name: String): (String, String) =
    parameter(text, name).split(",", 2).map(_.trim) match {
      case Array(first, second) => (first, second)
      case _ => throw new SquerallException(s"Transformation '$text' needs two parameters, e.g. $name(old,new)")
    }
}
