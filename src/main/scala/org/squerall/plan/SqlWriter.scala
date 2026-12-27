package org.squerall.plan

import org.squerall.Transformation._
import org.squerall.{DataSource, Transformation}

/**
 * Writes a plan as a single SQL query, whose columns are named after the variables.
 *
 * @param table name of the table holding the data of a source
 * @param kinds what is known about the types of the values
 */
class SqlWriter(dialect: Dialect, table: DataSource => String, kinds: ValueKinds = new ValueKinds) {

  import SqlWriter._

  def write(plan: Plan): String = new Writing(plan).sql

  private class Writing(plan: Plan) {

    /** SQL ignores the case of names but SPARQL does not, so ?n and ?N need different ones */
    private val names: Map[Variable, String] =
      allVariables(plan).foldLeft(Map.empty[Variable, String])((names, variable) => {
        val used = names.values.map(_.toLowerCase).toSet
        val candidates = variable.name +: Stream.from(2).map(i => s"${variable.name}_$i")
        names + (variable -> candidates.find(name => !used(name.toLowerCase)).get)
      })

    def sql: String = render(selectOf(plan))

    private def column(variable: Variable): String = dialect.name(names(variable))

    private def selectOf(plan: Plan): Select = plan match {
      case Scan(source, columns) =>
        def attribute(column: Column): String = s"t.${dialect.name(column.attribute)}"

        val values = columns.map(column => column.variable -> transform(attribute(column), source, column))
        Select(s"${table(source)} AS t", values, where =
          (values.map { case (_, sql) => s"$sql IS NOT NULL" } ++ columns.flatMap(column => dialect.presenceCondition(attribute(column), source))).distinct)

      case Filter(input, condition) =>
        val select = plain(input)
        select.copy(where = select.where :+ expression(condition, select, kinds.of(input, _)))

      case join@Join(left, right) =>
        val conditions = join.on.map(variable => compare(Comparison.Equal,
          s"l.${column(variable)}", kinds.of(left, variable), s"r.${column(variable)}", kinds.of(right, variable)))
        Select(
          s"${nested(left)} AS l\nJOIN ${nested(right)} AS r\nON ${conditions.mkString(" AND ")}",
          join.variables.map(variable =>
            variable -> s"${if (left.variables.contains(variable)) "l" else "r"}.${column(variable)}"))

      case Union(inputs) =>
        val selects = inputs.map(input => {
          val select = plain(input)
          select.copy(columns = select.columns.map { case (variable, sql) =>
            variable -> (if (isText(plan, variable) && !isText(input, variable)) dialect.asText(sql) else sql)
          })
        })
        over(s"(${selects.map(render).mkString("\nUNION ALL\n")})", inputs.head.variables)

      case Aggregate(input, by, functions) =>
        val select = plain(input)
        select.copy(
          columns = by.map(variable => variable -> select.expressionOf(variable)) ++ functions.map(function =>
            function.variable -> s"${function.function}(${select.expressionOf(function.of)})"),
          groupBy = by.map(select.expressionOf))

      case Project(input, variables) =>
        val select = selectOf(input)
        val mergeable = if (select.distinct) subquery(input) else select
        mergeable.copy(columns = variables.map(variable => variable -> mergeable.expressionOf(variable)))

      case Distinct(input) =>
        val select = selectOf(input)
        (if (select.orderBy.nonEmpty || select.limit.nonEmpty) subquery(input) else select).copy(distinct = true)

      case Sort(input, keys) =>
        val select = selectOf(input)
        val sortable = if (select.orderBy.nonEmpty || select.limit.nonEmpty) subquery(input) else select
        sortable.copy(orderBy = keys.map(key => key -> sortable.expressionOf(key.variable)))

      case Limit(input, size) =>
        val select = selectOf(input)
        (if (select.limit.nonEmpty) subquery(input) else select).copy(limit = Some(size))
    }

    /** Has nothing that is computed after WHERE, so conditions and groups can be added to it */
    private def plain(plan: Plan): Select = {
      val select = selectOf(plan)
      if (select.isPlain) select else subquery(plan)
    }

    private def nested(plan: Plan): String = s"(${render(selectOf(plan))})"

    private def subquery(plan: Plan): Select = over(nested(plan), plan.variables)

    private def over(from: String, variables: Seq[Variable]): Select =
      Select(s"$from AS t", variables.map(variable => variable -> s"t.${column(variable)}"))

    private def render(select: Select): String = {
      val columns = select.columns.map { case (variable, sql) => s"$sql AS ${column(variable)}" }
      val sortedBy = select.orderBy.map { case (key, sql) =>
        // After removing duplicates, only the selected columns are left
        val sorted = if (select.columns.exists(_._1 == key.variable)) column(key.variable) else sql
        s"$sorted ${if (key.ascending) "ASC" else "DESC"}"
      }

      def clause(keyword: String, items: Seq[String], separator: String): Seq[String] =
        if (items.isEmpty) Nil else Seq(items.mkString(s"$keyword ", separator, ""))

      (Seq(s"SELECT ${if (select.distinct) "DISTINCT " else ""}${columns.mkString(", ")}", s"FROM ${select.from}") ++
        clause("WHERE", select.where, " AND ") ++
        clause("GROUP BY", select.groupBy, ", ") ++
        clause("ORDER BY", sortedBy, ", ") ++
        clause("LIMIT", select.limit.map(_.toString).toSeq, "")).mkString("\n")
    }

    private def expression(expr: Expr, select: Select, kindsOf: Variable => Set[ValueKind]): String = expr match {
      case variable: Variable => select.expressionOf(variable)
      case TextConstant(value) => dialect.text(value)
      case NumberConstant(value) => value.toString
      case BooleanConstant(value) => value.toString
      case AsText(input, prefix, suffix) =>
        val sql = select.expressionOf(input)
        val text = if (kindsOf(input)(ValueKind.Text)) sql else dialect.asText(sql)
        if (prefix.isEmpty && suffix.isEmpty) text else s"CONCAT(${dialect.text(prefix)}, $text, ${dialect.text(suffix)})"
      case Comparison(left, operator, right) if isNumber(left, kindsOf) && mayBeText(right, kindsOf) =>
        s"${expression(left, select, kindsOf)} ${operator.symbol} ${asNumber(expression(right, select, kindsOf))}"
      case Comparison(left, operator, right) if mayBeText(left, kindsOf) && isNumber(right, kindsOf) =>
        s"${asNumber(expression(left, select, kindsOf))} ${operator.symbol} ${expression(right, select, kindsOf)}"
      case Comparison(left: Variable, operator, right: Variable) =>
        compare(operator, select.expressionOf(left), kindsOf(left), select.expressionOf(right), kindsOf(right))
      case Comparison(left, operator, right) =>
        s"${expression(left, select, kindsOf)} ${operator.symbol} ${expression(right, select, kindsOf)}"
      case Like(input, pattern) => s"${expression(input, select, kindsOf)} LIKE ${dialect.text(pattern)}"
      // SQL and SPARQL agree on missing values: conditions on them are neither true nor false
      case And(left, right) => s"(${expression(left, select, kindsOf)} AND ${expression(right, select, kindsOf)})"
      case Or(left, right) => s"(${expression(left, select, kindsOf)} OR ${expression(right, select, kindsOf)})"
      case Not(input) => s"NOT (${expression(input, select, kindsOf)})"
    }
  }

  private def isNumber(expr: Expr, kindsOf: Variable => Set[ValueKind]): Boolean = expr match {
    case _: NumberConstant => true
    case variable: Variable => ValueKind.areNumbers(kindsOf(variable))
    case _ => false
  }

  private def mayBeText(expr: Expr, kindsOf: Variable => Set[ValueKind]): Boolean = expr match {
    case variable: Variable => ValueKind.mayBeText(kindsOf(variable))
    case _ => false
  }

  /** Engines do not agree on comparing text with numbers: Presto refuses to, and Spark may drop the decimals */
  private def asNumber(sql: String): String = s"TRY_CAST($sql AS DOUBLE)"

  /** Values of different types are the same if they are written the same, except that 1.0 is also 1 */
  private def compare(operator: Comparison.Operator, left: String, leftKinds: Set[ValueKind], right: String, rightKinds: Set[ValueKind]): String = {
    def side(sql: String, kinds: Set[ValueKind], otherKinds: Set[ValueKind]): String = {
      def areFractional(kinds: Set[ValueKind]) = ValueKind.areNumbers(kinds) && kinds(ValueKind.Fractional)

      if (kinds(ValueKind.Text) && areFractional(otherKinds)) asNumber(sql)
      else if (otherKinds(ValueKind.Text) && !kinds(ValueKind.Text) && !areFractional(kinds)) dialect.asText(sql)
      else sql
    }

    s"${side(left, leftKinds, rightKinds)} ${operator.symbol} ${side(right, rightKinds, leftKinds)}"
  }

  /** Each transformation wraps the expression resulting from the previous ones */
  private def transform(sql: String, source: DataSource, column: Column): String = {
    import column.transformations

    transformations.indices.foldLeft(sql)((sql, i) => {
      val kind = kinds.of(source, column.attribute, transformations.take(i))
      lazy val text = if (kind == ValueKind.Text) sql else dialect.asText(sql)
      transformations(i) match {
        case ToInt => s"CAST($sql AS INTEGER)"
        case ToNumber(numberType) => s"TRY_CAST($sql AS ${numberType.sql})"
        case Scale(operator, operand) =>
          val number = if (ValueKind.mayBeText(Set(kind))) s"TRY_CAST($sql AS BIGINT)" else sql
          s"($number $operator $operand)"
        case Skip(value) => s"NULLIF($text, ${dialect.text(value)})" // NULL never joins
        case Substitute(value, replacement) =>
          s"CASE WHEN $text = ${dialect.text(value)} THEN ${dialect.text(replacement)} ELSE $text END"
        case Replace(substring, replacement) => s"REPLACE($text, ${dialect.text(substring)}, ${dialect.text(replacement)})"
        case Prefix(prefix) => s"CONCAT(${dialect.text(prefix)}, $text)"
        case Postfix(postfix) => s"CONCAT($text, ${dialect.text(postfix)})"
      }
    })
  }

  /** Whether any of the values of a variable is known to be text */
  private def isText(plan: Plan, variable: Variable): Boolean = kinds.of(plan, variable)(ValueKind.Text)
}

object SqlWriter {

  /**
   * A SELECT being written. Operators are added to the same one as long as SQL computes them in that order. In
   * particular, sorting has to stay in the outermost one, as the order of a subquery is not kept.
   *
   * @param columns variables and the SQL computing them from the tables in FROM, as the other clauses do
   */
  private case class Select(from: String,
                            columns: Seq[(Variable, String)],
                            distinct: Boolean = false,
                            where: Seq[String] = Nil,
                            groupBy: Seq[String] = Nil,
                            orderBy: Seq[(SortKey, String)] = Nil,
                            limit: Option[Long] = None) {

    def expressionOf(variable: Variable): String = columns.collectFirst { case (`variable`, sql) => sql }.get

    def isPlain: Boolean = !distinct && groupBy.isEmpty && orderBy.isEmpty && limit.isEmpty
  }

  private def allVariables(plan: Plan): Seq[Variable] = {
    val inputs = plan match {
      case _: Scan => Nil
      case Filter(input, _) => Seq(input)
      case Join(left, right) => Seq(left, right)
      case Union(inputs) => inputs
      case Aggregate(input, _, _) => Seq(input)
      case Project(input, _) => Seq(input)
      case Distinct(input) => Seq(input)
      case Sort(input, _) => Seq(input)
      case Limit(input, _) => Seq(input)
    }
    // Those of the results first, so that they are the ones keeping their names
    (plan.variables ++ inputs.flatMap(allVariables)).distinct
  }
}
