package org.squerall.plan

import org.squerall.SquerallException

/** Expression over the variables of a plan */
sealed trait Expr

/** @param name without question mark */
case class Variable(name: String) extends Expr

case class TextConstant(value: String) extends Expr

case class NumberConstant(value: BigDecimal) extends Expr

case class BooleanConstant(value: Boolean) extends Expr

case class Comparison(left: Expr, operator: Comparison.Operator, right: Expr) extends Expr

/** @param pattern as in SQL LIKE, where % matches any characters and _ a single one */
case class Like(input: Expr, pattern: String) extends Expr

/** Text made of the value of a variable, whatever its type, between two others */
case class AsText(input: Variable, prefix: String = "", suffix: String = "") extends Expr

case class And(left: Expr, right: Expr) extends Expr

case class Or(left: Expr, right: Expr) extends Expr

case class Not(input: Expr) extends Expr

object Comparison {

  /** @param symbol the same in SPARQL and in SQL */
  sealed abstract class Operator(val symbol: String)

  case object Equal extends Operator("=")

  case object NotEqual extends Operator("!=")

  case object Less extends Operator("<")

  case object LessOrEqual extends Operator("<=")

  case object Greater extends Operator(">")

  case object GreaterOrEqual extends Operator(">=")

  private val Operators = Seq(Equal, NotEqual, Less, LessOrEqual, Greater, GreaterOrEqual)

  def operator(symbol: String): Operator = Operators.find(_.symbol == symbol).getOrElse(
    throw new SquerallException(s"Query not supported: the operator $symbol"))
}
