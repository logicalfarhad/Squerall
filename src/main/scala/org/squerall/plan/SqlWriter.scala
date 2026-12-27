package org.squerall.plan

import org.squerall.Transformation._
import org.squerall.{DataSource, Transformation}

/** What differs from one SQL engine to another */
trait Dialect {

  /** Quotes the name of a column */
  def name(name: String): String

  def text(value: String): String

  /** Turns an expression of any type into text, where the engine does not do it by itself */
  def asText(sql: String): String

  /** Condition leaving out the missing values of an attribute, where these are not nulls */
  def isPresent(attribute: String, source: DataSource): Option[String] = None
}

object SparkDialect extends Dialect {
  override def name(name: String): String = "`" + name.replace("`", "``") + "`"

  override def text(value: String): String = "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'"

  override def asText(sql: String): String = sql
}

object PrestoDialect extends Dialect {
  override def name(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""

  override def text(value: String): String = "'" + value.replace("'", "''") + "'"

  /** Presto does not compare text with other types */
  override def asText(sql: String): String = s"CAST($sql AS VARCHAR)"

  /** Hive reads the missing values of CSV files as empty text, unlike Spark */
  override def isPresent(attribute: String, source: DataSource): Option[String] =
    if (source.sourceType == "csv") Some(s"${asText(attribute)} != ''") else None
}

/**
 * Writes a plan as a single SQL query, whose columns are named after the variables.
 *
 * @param table name of the table holding the data of a source
 */
class SqlWriter(dialect: Dialect, table: DataSource => String) {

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

        val values = columns.map(column => column.variable -> transform(attribute(column), column.transformations))
        Select(s"${table(source)} AS t", values, where =
          (values.map { case (_, sql) => s"$sql IS NOT NULL" } ++ columns.flatMap(column => dialect.isPresent(attribute(column), source))).distinct)

      case Filter(input, condition) =>
        val select = plain(input)
        select.copy(where = select.where :+ expression(condition, select, isText(input, _)))

      case join@Join(left, right) =>
        val conditions = join.on.map(variable => compare(Comparison.Equal,
          s"l.${column(variable)}", isText(left, variable), s"r.${column(variable)}", isText(right, variable)))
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

    private def expression(expr: Expr, select: Select, isText: Variable => Boolean): String = expr match {
      case variable: Variable => select.expressionOf(variable)
      case TextConstant(value) => dialect.text(value)
      case NumberConstant(value) => value.toString
      case BooleanConstant(value) => value.toString
      case AsText(input, prefix, suffix) =>
        val sql = select.expressionOf(input)
        val text = if (isText(input)) sql else dialect.asText(sql)
        if (prefix.isEmpty && suffix.isEmpty) text else s"CONCAT(${dialect.text(prefix)}, $text, ${dialect.text(suffix)})"
      case Comparison(left: Variable, operator, right: Variable) =>
        compare(operator, select.expressionOf(left), isText(left), select.expressionOf(right), isText(right))
      case Comparison(left, operator, right) =>
        s"${expression(left, select, isText)} ${operator.symbol} ${expression(right, select, isText)}"
      case Like(input, pattern) => s"${expression(input, select, isText)} LIKE ${dialect.text(pattern)}"
      // SQL and SPARQL agree on missing values: conditions on them are neither true nor false
      case And(left, right) => s"(${expression(left, select, isText)} AND ${expression(right, select, isText)})"
      case Or(left, right) => s"(${expression(left, select, isText)} OR ${expression(right, select, isText)})"
      case Not(input) => s"NOT (${expression(input, select, isText)})"
    }
  }

  private def compare(operator: Comparison.Operator, left: String, isLeftText: Boolean, right: String, isRightText: Boolean): String = {
    def side(sql: String, isText: Boolean, isOtherText: Boolean) = if (isOtherText && !isText) dialect.asText(sql) else sql

    s"${side(left, isLeftText, isRightText)} ${operator.symbol} ${side(right, isRightText, isLeftText)}"
  }

  /** Each transformation wraps the expression resulting from the previous ones */
  private def transform(column: String, transformations: Seq[Transformation]): String =
    transformations.indices.foldLeft(column)((sql, i) => {
      lazy val text = if (becomesText(transformations.take(i))) sql else dialect.asText(sql)
      transformations(i) match {
        case ToInt => s"CAST($sql AS INTEGER)"
        case ToNumber(numberType) => s"TRY_CAST($sql AS ${numberType.sql})"
        case Scale(operator, operand) => s"($sql $operator $operand)"
        case Skip(value) => s"NULLIF($text, ${dialect.text(value)})" // NULL never joins
        case Substitute(value, replacement) =>
          s"CASE WHEN $text = ${dialect.text(value)} THEN ${dialect.text(replacement)} ELSE $text END"
        case Replace(substring, replacement) => s"REPLACE($text, ${dialect.text(substring)}, ${dialect.text(replacement)})"
        case Prefix(prefix) => s"CONCAT(${dialect.text(prefix)}, $text)"
        case Postfix(postfix) => s"CONCAT($text, ${dialect.text(postfix)})"
      }
    })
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

  /** Whether transformations turn values of any type into text */
  private def becomesText(transformations: Seq[Transformation]): Boolean =
    transformations.foldLeft(false)((isText, transformation) => transformation match {
      case ToInt | _: ToNumber => false
      case _: Scale => isText
      case _ => true
    })

  /** Whether the values of a variable became text. The type that they have in the source is unknown */
  private def isText(plan: Plan, variable: Variable): Boolean = plan match {
    case Scan(_, columns) => columns.find(_.variable == variable).exists(column => becomesText(column.transformations))
    case Filter(input, _) => isText(input, variable)
    case Join(left, right) => isText(if (left.variables.contains(variable)) left else right, variable)
    case Union(inputs) => inputs.exists(isText(_, variable))
    case Aggregate(input, by, _) => by.contains(variable) && isText(input, variable)
    case Project(input, _) => isText(input, variable)
    case Distinct(input) => isText(input, variable)
    case Sort(input, _) => isText(input, variable)
    case Limit(input, _) => isText(input, variable)
  }
}
