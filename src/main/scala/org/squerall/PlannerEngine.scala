package org.squerall

/** Answers queries with the planner that precedes query plans. Only for Presto, until it uses them too */
class PlannerEngine[A](executor: QueryExecutor[A]) extends Engine with Logging {

  override def prepare(): Unit = executor.prepare()

  override def compile(sparql: String, transformations: Seq[JoinTransformation], mapper: Mapper): () => Results = {
    val query = new QueryAnalyser(sparql)
    val planner = new Planner(query)
    planner.checkStarsConnected()
    planner.checkTransformations(transformations)

    val starQueries = query.stars.toSeq.map { case (star, predicatesObjects) =>
      planner.starQuery(star, mapper.findDataSources(star, predicatesObjects), transformations)
    }

    () => {
      val dataByStar = starQueries.map(starQuery => starQuery.star -> executor.query(starQuery)).toMap
      val joined = if (dataByStar.size > 1) executor.join(planner.joins, dataByStar) else dataByStar.values.head
      executor.run(applyModifiers(joined, query, planner.selectedColumns))
    }
  }

  /** Applies GROUP BY, ORDER BY, SELECT and LIMIT */
  private def applyModifiers(data: A, query: QueryAnalyser, selectedColumns: Seq[String]): A = {
    val columns = selectedColumns ++ query.groupBy.toSeq.flatMap(_.aggregates).map(_.resultColumn)
    logger.info(s"Selected columns: $columns, ordered by: ${query.orderBy}")

    def sort(data: A): A = if (query.orderBy.isEmpty) data else executor.orderBy(data, query.orderBy)

    def project(data: A): A = executor.project(data, columns, query.isDistinct)

    val grouped = query.groupBy.fold(data)(executor.groupBy(data, _))

    // DISTINCT does not preserve order, so sort after it whenever the sorting columns are still there
    val sortLast = query.isDistinct && query.orderBy.forall(column => columns.contains(column.name))
    val projected = if (sortLast) sort(project(grouped)) else project(sort(grouped))

    query.limit.fold(projected)(executor.limit(projected, _))
  }
}
