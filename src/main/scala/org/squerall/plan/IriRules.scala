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

  def requireOneAttribute(template: IriTemplate): Unit =
    if (template.hasOtherAttributes) unsupported(s"comparing whole IRIs of the rr:template $template, which has several attributes")

  def rejectPlain(what: String, constant: Expr, template: Option[IriTemplate]): Nothing = {
    val value = constant match {
      case TextConstant(text) => text
      case NumberConstant(number) => number.toString
      case BooleanConstant(boolean) => boolean.toString
      case other => other.toString
    }
    unsupported(s"comparing $what with $value, as the mappings make IRIs of it" +
      template.fold("")(template => s". Use <${template.prefix}$value${template.suffix}> instead"))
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
