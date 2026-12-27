package org.squerall.plan

import org.squerall.DataSource

/** What differs from one SQL engine to another */
trait Dialect {

  /** Quotes the name of a column */
  def name(name: String): String

  def text(value: String): String

  /** Turns an expression of any type into text, where the engine does not do it by itself */
  def asText(sql: String): String

  /** Condition leaving out the missing values of an attribute, where these are not nulls */
  def presenceCondition(attribute: String, source: DataSource): Option[String] = None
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
  override def presenceCondition(attribute: String, source: DataSource): Option[String] =
    if (source.sourceType == "csv") Some(s"${asText(attribute)} != ''") else None
}
