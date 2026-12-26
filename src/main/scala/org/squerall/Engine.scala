package org.squerall

/** Computes queries, in two steps so that only the execution is timed */
trait Engine {

  /** Whatever has to be done once before a query, which is not a part of its execution time */
  def prepare(): Unit

  /**
   * Checks a query and works out how to answer it, without accessing the sources.
   *
   * @param query           in standard SPARQL
   * @param transformations those that the query declares
   * @return executes the query, only once, until its last result
   */
  def compile(query: String, transformations: Seq[JoinTransformation], mapper: Mapper): () => Results
}

/** Number of rows and first ones. Computed on demand, as it may need reading what the query has written */
class Results(val columns: Seq[String], countRows: => Long, firstRows: => Seq[Seq[Any]]) {
  lazy val size: Long = countRows
  lazy val first: Seq[Seq[Any]] = firstRows
}

object Results {
  /** How many rows are shown, whatever the engine */
  val MaxShown = 50
}
