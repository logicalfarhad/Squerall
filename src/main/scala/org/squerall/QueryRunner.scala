package org.squerall

import org.squerall.plan.PlanBuilder

/**
 * Answers a SPARQL query with the given engine.
 *
 * Originally created by mmami on 26.01.17
 */
class QueryRunner(engine: Engine) extends Logging {

  def run(queryFile: String, mappingsFile: String, configFile: String): Unit = {
    val queryText = Files.read(queryFile, "query")
    println(s"Going to execute the query: \n$queryText")

    logger.info("QUERY ANALYSIS")
    val (sparql, transformations) = JoinTransformation.extract(queryText)
    val plan = new PlanBuilder(new Mapper(mappingsFile, configFile).findSources).build(sparql, transformations)
    val execute = engine.compile(plan)

    engine.prepare()

    // From accessing the sources to the last result, so that the same work is measured for all the engines
    logger.info("QUERY EXECUTION")
    val start = System.nanoTime()
    val results = execute()
    val milliseconds = (System.nanoTime() - start) / 1000000

    show(results)
    println(s"Query execution time: $milliseconds ms")
  }

  private def show(results: Results): Unit = {
    println(s"Results (showing first ${Results.MaxShown}):")
    println(results.columns.mkString("[", ",", "]"))
    results.first.foreach(row => println(row.mkString("[", ",", "]")))
    println(s"Number of results: ${results.size}")
  }
}
