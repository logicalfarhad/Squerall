package org.squerall.plan

import org.squerall.Transformation.{Scale, ToInt, ToNumber}
import org.squerall.{DataSource, Transformation}

/** What is known about the type of some values, before accessing their source */
private[plan] sealed trait ValueKind

private[plan] object ValueKind {

  case object Number extends ValueKind

  /** Made by a transformation */
  case object Text extends ValueKind

  /** From a CSV file, where the mappings do not declare a type. Presto may still have a table giving them another one */
  case object PossiblyText extends ValueKind

  /** Whatever the source says */
  case object Unknown extends ValueKind

  /** Of the values of an attribute, after transforming them */
  def of(source: DataSource, transformations: Seq[Transformation]): ValueKind = transformations.lastOption match {
    case Some(ToInt | _: ToNumber | _: Scale) => Number
    case Some(_) => Text
    case None => if (source.sourceType == "csv") PossiblyText else Unknown
  }

  /** Several ones if a variable comes from several sources */
  def of(plan: Plan, variable: Variable): Set[ValueKind] = plan match {
    case Scan(source, columns) => columns.find(_.variable == variable).map(column => of(source, column.transformations)).toSet
    case Filter(input, _) => of(input, variable)
    case Join(left, right) => of(if (left.variables.contains(variable)) left else right, variable)
    case Union(inputs) => inputs.flatMap(of(_, variable)).toSet
    case Aggregate(input, _, functions) => functions.find(_.variable == variable) match {
      case Some(AggregateColumn(_, "min" | "max", aggregated)) => of(input, aggregated)
      case Some(_) => Set(Number)
      case None => of(input, variable)
    }
    case Project(input, _) => of(input, variable)
    case Distinct(input) => of(input, variable)
    case Sort(input, _) => of(input, variable)
    case Limit(input, _) => of(input, variable)
  }
}
