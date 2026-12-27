package org.squerall.plan

import org.squerall.Transformation.{Scale, ToInt, ToNumber}
import org.squerall.{DataSource, NumberType, Transformation}

/** What is known about the type of some values */
sealed trait ValueKind

object ValueKind {

  case object Integer extends ValueKind

  /** Number that may have decimals */
  case object Fractional extends ValueKind

  case object Text extends ValueKind

  /** From a CSV file, where the mappings do not declare a type. Presto may still have a table giving them another one */
  case object PossiblyText extends ValueKind

  case object Unknown extends ValueKind

  private val Numbers: Set[ValueKind] = Set(Integer, Fractional)

  private val TextKinds: Set[ValueKind] = Set(Text, PossiblyText)

  def areNumbers(kinds: Set[ValueKind]): Boolean = kinds.nonEmpty && kinds.subsetOf(Numbers)

  def mayBeText(kinds: Set[ValueKind]): Boolean = kinds.exists(TextKinds)

  /** Of an attribute, before accessing its source */
  def expected(source: DataSource, attribute: String): ValueKind =
    if (source.sourceType == "csv") PossiblyText else Unknown

  /** @param name type in Presto, e.g. varchar(20) */
  def ofPrestoType(name: String): ValueKind = name.toLowerCase.takeWhile(_ != '(') match {
    case "varchar" | "char" => Text
    case "tinyint" | "smallint" | "integer" | "bigint" => Integer
    case "real" | "double" | "decimal" => Fractional
    case _ => Unknown
  }
}

/**
 * Finds the kinds of the values of a plan.
 *
 * @param ofAttribute of an attribute of a source, before transforming it
 */
class ValueKinds(ofAttribute: (DataSource, String) => ValueKind = ValueKind.expected) {

  import ValueKind._

  def of(source: DataSource, attribute: String, transformations: Seq[Transformation]): ValueKind =
    transformations.foldLeft(ofAttribute(source, attribute))((kind, transformation) => transformation match {
      case ToInt | ToNumber(NumberType.Integer) => Integer
      case _: ToNumber => Fractional
      case _: Scale => if (kind == Integer || mayBeText(Set(kind))) Integer else Fractional // Text is read as integers
      case _ => Text
    })

  /** Several ones if a variable comes from several sources */
  def of(plan: Plan, variable: Variable): Set[ValueKind] = plan match {
    case Scan(source, columns) =>
      columns.find(_.variable == variable).map(column => of(source, column.attribute, column.transformations)).toSet
    case Filter(input, _) => of(input, variable)
    case Join(left, right) => of(if (left.variables.contains(variable)) left else right, variable)
    case Union(inputs) => inputs.flatMap(of(_, variable)).toSet
    case Aggregate(input, _, functions) => functions.find(_.variable == variable) match {
      case Some(AggregateColumn(_, "min" | "max", aggregated)) => of(input, aggregated)
      case Some(AggregateColumn(_, "count", _)) => Set(Integer)
      case Some(_) => Set(Fractional)
      case None => of(input, variable)
    }
    case Project(input, _) => of(input, variable)
    case Distinct(input) => of(input, variable)
    case Sort(input, _) => of(input, variable)
    case Limit(input, _) => of(input, variable)
  }
}
