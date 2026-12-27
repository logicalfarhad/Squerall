package org.squerall.plan

import org.apache.jena.sparql.expr.NodeValue
import org.squerall.IriTemplate
import org.squerall.SupportedFragment.unsupported

import scala.util.Try

/** How IRIs and constants compare, for both triple patterns and conditions */
private[plan] object IriRules {

  /** Compares the IDs as text, as their type in the source is unknown */
  def compareId(variable: Variable, operator: Comparison.Operator, template: IriTemplate, iri: String): Expr = {
    requireOneAttribute(template)
    template.idIn(iri) match {
      case Some(id) => Comparison(AsText(variable), operator, TextConstant(id))
      case None => BooleanConstant(operator == Comparison.NotEqual)
    }
  }

  /** The IRI is encoded, but those of the values are not */
  def compareWhole(variable: Variable, operator: Comparison.Operator, templates: Set[IriTemplate], iri: String): Expr = {
    val decoded = templates.flatMap(template => template.idIn(iri).map(id => template.prefix + id + template.suffix)).toSeq.sorted
    val comparisons = decoded.map(text => Comparison(variable, operator, TextConstant(text)): Expr)
    comparisons.reduceOption((left, right) => if (operator == Comparison.NotEqual) And(left, right) else Or(left, right))
      .getOrElse(BooleanConstant(operator == Comparison.NotEqual))
  }

  /** Only the last attribute of a template is read, which is not enough to tell its IRIs apart */
  def requireOneAttribute(template: IriTemplate): Unit =
    if (template.hasOtherAttributes) unsupported(s"comparing IRIs of the rr:template $template, which has several attributes")

  def rejectPlain(what: String, constant: Expr, template: Option[IriTemplate]): Nothing = {
    val value = textOf(constant)
    unsupported(s"comparing $what with $value, as the mappings make IRIs of it" +
      template.fold("")(template => s". Use <${template.prefix}$value${template.suffix}> instead"))
  }

  /** Numbers are never equal to other values, but the engines would convert one of them */
  def checkNumber(what: String, kinds: Set[ValueKind], constant: Expr): Unit = constant match {
    case _: TextConstant | _: BooleanConstant if kinds == Set(ValueKind.Number) =>
      val value = textOf(constant)
      unsupported(s"""comparing $what with "$value", as its values are numbers""" +
        (if (Try(BigDecimal(value)).isSuccess) s". Use $value without quotes instead" else ""))
    case _ =>
  }

  private def textOf(constant: Expr): String = constant match {
    case TextConstant(text) => text
    case NumberConstant(number) => number.toString
    case BooleanConstant(boolean) => boolean.toString
    case other => other.toString
  }

  def constantOf(value: NodeValue): Expr =
    if (value.isNumber) {
      val text = value.asNode.getLiteralLexicalForm
      // NaN and INF are numbers too
      Try(BigDecimal(text)).map(NumberConstant).getOrElse(unsupported(s"the number $text"))
    }
    else if (value.isBoolean) BooleanConstant(value.getBoolean)
    else if (value.isString) TextConstant(value.getString)
    else unsupported(s"the constant $value")
}
