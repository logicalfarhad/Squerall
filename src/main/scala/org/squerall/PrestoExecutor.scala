package org.squerall

import org.squerall.plan.{PlanBuilder, PrestoDialect, SqlWriter}

import java.sql.{Connection, DriverManager, SQLException}
import scala.collection.mutable.ArrayBuffer

/** @param prestoUri JDBC URL, e.g. jdbc:presto://localhost:8080 */
class PrestoExecutor(prestoUri: String) extends Engine with Logging {

  private lazy val connection: Connection = failingClearly(DriverManager.getConnection(prestoUri, "presto_user", null))

  override def prepare(): Unit = connection

  override def compile(query: String, transformations: Seq[JoinTransformation], mapper: Mapper): () => Results = {
    val plan = new PlanBuilder(mapper.findDataSources).build(query, transformations)
    val sql = new SqlWriter(PrestoDialect, source => Connector.of(source).prestoTable(source)).write(plan)
    () => run(sql)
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
