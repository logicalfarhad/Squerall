package org.squerall

import org.squerall.plan.{Plan, PrestoDialect, SqlWriter, ValueKind, ValueKinds}

import java.sql.{Connection, DriverManager, SQLException}
import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer

/** @param prestoUri JDBC URL, e.g. jdbc:presto://localhost:8080 */
class PrestoEngine(prestoUri: String) extends Engine with Logging {

  private lazy val connection: Connection = failingClearly(DriverManager.getConnection(prestoUri, "presto_user", null))

  override def prepare(): Unit = connection

  override def compile(plan: Plan): () => Results = {
    val sql = new SqlWriter(PrestoDialect, tableOf, new ValueKinds(kindOf)).write(plan)
    () => run(sql)
  }

  private def tableOf(source: DataSource): String = Connector.of(source).prestoTable(source)

  private val kindsByTable = mutable.Map.empty[String, Map[String, ValueKind]]

  /** Presto does not compare text with numbers, so the actual types are needed to convert them */
  private def kindOf(source: DataSource, attribute: String): ValueKind = {
    val table = tableOf(source)
    // Presto ignores the case of names. Missing columns are reported when running the query
    kindsByTable.getOrElseUpdate(table, readKinds(table)).getOrElse(attribute.toLowerCase, ValueKind.Unknown)
  }

  private def readKinds(table: String): Map[String, ValueKind] = failingClearly {
    val statement = connection.createStatement
    try {
      val columns = statement.executeQuery(s"SHOW COLUMNS FROM $table")
      Iterator.continually(columns).takeWhile(_.next())
        .map(column => column.getString(1).toLowerCase -> ValueKind.ofPrestoType(column.getString(2))).toMap
    } finally statement.close()
  }

  /** Executes a query, only once, until its last result */
  def run(sql: String): Results = {
    logger.info(s"\nQuery:\n$sql")

    try failingClearly {
      val rows = connection.createStatement.executeQuery(sql)
      val metadata = rows.getMetaData
      val columns = 1 to metadata.getColumnCount

      // Presto sends the results while computing them, so the query only ends with the last one
      val first = ArrayBuffer.empty[Seq[Any]]
      var size = 0L
      while (rows.next()) {
        if (size < Results.MaxShown) first += columns.map(rows.getString)
        size += 1
      }
      new Results(columns.map(metadata.getColumnName), size, first)
    } finally connection.close()
  }

  private def failingClearly[R](action: => R): R =
    try action
    catch {
      case e: SQLException =>
        // E.g. Error executing query (Failed to connect to localhost)
        val cause = Option(e.getCause).flatMap(cause => Option(cause.getMessage)).filterNot(e.getMessage.contains(_))
        throw new SquerallException(s"Presto failed: ${e.getMessage}${cause.fold("")(" (" + _ + ")")}", e)
    }
}
