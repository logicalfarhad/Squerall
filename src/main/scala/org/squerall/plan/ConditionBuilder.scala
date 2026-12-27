package org.squerall.plan

import org.apache.jena.sparql.core.Var
import org.apache.jena.sparql.expr.{E_LogicalAnd, E_LogicalNot, E_LogicalOr, E_Regex, ExprFunction2, Expr => JenaExpr}
import org.squerall.Logging
import org.squerall.SupportedFragment.unsupported

/**
 * Translates the conditions of FILTER and HAVING.
 *
 * @param variableOf name in the query of the variables of Jena
 * @param input      what the conditions apply to
 */
private[plan] class ConditionBuilder(variableOf: Var => Variable, input: Plan) extends Logging {

  import input.termOf

  def build(expr: JenaExpr): Expr = expr match {
    case and: E_LogicalAnd => And(build(and.getArg1), build(and.getArg2))
    case or: E_LogicalOr => Or(build(or.getArg1), build(or.getArg2))
    case not: E_LogicalNot => Not(build(not.getArg))
    case regex: E_Regex => operand(regex.getArg(1)) match {
      case variable: Variable if termOf(variable) != Plain => unsupported(s"regex on ?${variable.name}, whose values are IRIs")
      case text => Like(text, regex.getArg(2).getConstant.getString)
    }
    case comparison: ExprFunction2 =>
      val operator = Comparison.operator(comparison.getOpName)
      (iriIn(comparison.getArg1), iriIn(comparison.getArg2)) match {
        case (None, None) => compare(operand(comparison.getArg1), operator, operand(comparison.getArg2))
        case (None, Some(iri)) => compareWithIri(operand(comparison.getArg1), operator, iri)
        case (Some(iri), None) => compareWithIri(operand(comparison.getArg2), operator, iri)
        case _ => unsupported(s"FILTER $expr, comparing two constants")
      }
    case _ => unsupported(s"FILTER $expr")
  }

  private def operand(expr: JenaExpr): Expr =
    if (expr.isVariable) variableOf(expr.asVar)
    else if (expr.isConstant) IriRules.constantOf(expr.getConstant)
    else unsupported(s"the expression $expr")

  private def iriIn(expr: JenaExpr): Option[String] =
    if (expr.isConstant && expr.getConstant.isIRI) Some(expr.getConstant.asNode.getURI) else None

  private def checkIriOperator(operator: Comparison.Operator): Unit =
    if (operator != Comparison.Equal && operator != Comparison.NotEqual)
      unsupported(s"comparing IRIs with ${operator.symbol}, only with = and !=")

  private def compareWithIri(operand: Expr, operator: Comparison.Operator, iri: String): Expr = {
    checkIriOperator(operator)
    operand match {
      case variable: Variable => termOf(variable) match {
        case Plain => unsupported(s"comparing ?${variable.name} with <$iri>, as the mappings do not have an rr:template for all its values")
        case IriId(template) => IriRules.compareId(variable, operator, template, iri)
        case WholeIri(templates) => IriRules.compareWhole(variable, operator, templates, iri)
      }
      case _ => unsupported(s"comparing <$iri> with something else than a variable")
    }
  }

  private def compare(left: Expr, operator: Comparison.Operator, right: Expr): Expr = (left, right) match {
    case (one: Variable, other: Variable) => (termOf(one), termOf(other)) match {
      case (Plain, Plain) => Comparison(one, operator, other)
      case (Plain, _) | (_, Plain) =>
        logger.warn(s"Comparing the IDs of IRIs with plain values: ?${one.name} ${operator.symbol} ?${other.name}")
        Comparison(one, operator, other)
      case (IriId(template), IriId(otherTemplate)) =>
        checkIriOperator(operator)
        if (template == otherTemplate) {
          IriRules.requireOneAttribute(template)
          Comparison(one, operator, other)
        } else BooleanConstant(operator == Comparison.NotEqual)
      case (oneTerm, otherTerm) =>
        checkIriOperator(operator)
        Comparison(wholeIri(one, oneTerm), operator, wholeIri(other, otherTerm))
    }
    case (variable: Variable, constant) => checkConstant(variable, constant); Comparison(left, operator, right)
    case (constant, variable: Variable) => checkConstant(variable, constant); Comparison(left, operator, right)
    case _ => Comparison(left, operator, right)
  }

  private def wholeIri(variable: Variable, term: Term): Expr = term match {
    case IriId(template) => IriRules.requireOneAttribute(template); AsText(variable, template.prefix, template.suffix)
    case _ => variable
  }

  /** It would be a mistake, as IRIs and numbers are different from any other value */
  private def checkConstant(variable: Variable, constant: Expr): Unit = termOf(variable) match {
    case Plain => IriRules.checkNumber(s"?${variable.name}", new ValueKinds().of(input, variable), constant)
    case IriId(template) => IriRules.rejectPlain(s"?${variable.name}", constant, Some(template))
    case _: WholeIri => IriRules.rejectPlain(s"?${variable.name}", constant, None)
  }
}
