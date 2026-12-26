package org.squerall.plan

import org.squerall.{DataSource, Transformation}

/**
 * What a query computes, whatever the engine. Every operator returns rows whose columns are variables of the query.
 *
 * See docs/query-plan-design.md
 */
sealed trait Plan {
  def variables: Seq[Variable]
}

/**
 * Reads the triples sharing a subject from one source. Rows where any of the columns is missing are left out, as they
 * do not have all of these triples.
 *
 * Transformations belong here and not to the joins, so that a variable has the same value on both sides of a join.
 */
case class Scan(source: DataSource, columns: Seq[Column]) extends Plan {
  override def variables: Seq[Variable] = columns.map(_.variable)
}

/** Attribute of a source, after transforming its values, and the variable it becomes */
case class Column(variable: Variable, attribute: String, transformations: Seq[Transformation] = Nil)

case class Filter(input: Plan, condition: Expr) extends Plan {
  override def variables: Seq[Variable] = input.variables
}

/** Pairs the rows having equal values in all the variables that both sides share. These are returned once */
case class Join(left: Plan, right: Plan) extends Plan {
  def on: Seq[Variable] = left.variables.filter(right.variables.contains)

  override def variables: Seq[Variable] = left.variables ++ right.variables.filterNot(left.variables.contains)
}

/** All the rows of inputs that have the same variables, keeping duplicates */
case class Union(inputs: Seq[Plan]) extends Plan {
  override def variables: Seq[Variable] = inputs.head.variables
}

case class Aggregate(input: Plan, by: Seq[Variable], functions: Seq[AggregateColumn]) extends Plan {
  override def variables: Seq[Variable] = by ++ functions.map(_.variable)
}

/** @param function sum, min, max, avg or count */
case class AggregateColumn(variable: Variable, function: String, of: Variable)

case class Project(input: Plan, variables: Seq[Variable]) extends Plan

case class Distinct(input: Plan) extends Plan {
  override def variables: Seq[Variable] = input.variables
}

case class Sort(input: Plan, keys: Seq[SortKey]) extends Plan {
  override def variables: Seq[Variable] = input.variables
}

case class SortKey(variable: Variable, ascending: Boolean)

case class Limit(input: Plan, size: Long) extends Plan {
  override def variables: Seq[Variable] = input.variables
}
