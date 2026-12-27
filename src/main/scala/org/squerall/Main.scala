package org.squerall

object Main {

  private val Usage = "Usage: Main <query file> <mappings file> <config file> <Spark master | Presto JDBC URL> " +
    "<reorder joins: r|n, currently ignored> <engine: s|p> [output directory, Spark only]"

  def main(args: Array[String]): Unit = args match {
    case Array(queryFile, mappingsFile, configFile, engineUri, _, "s") =>
      answer(new SparkEngine(engineUri, outputPath = None), queryFile, mappingsFile, configFile)
    case Array(queryFile, mappingsFile, configFile, engineUri, _, "s", outputPath) =>
      answer(new SparkEngine(engineUri, Some(outputPath)), queryFile, mappingsFile, configFile)
    case Array(queryFile, mappingsFile, configFile, engineUri, _, "p") =>
      answer(new PrestoEngine(engineUri), queryFile, mappingsFile, configFile)
    case _ => fail(Usage)
  }

  private def answer(engine: Engine, queryFile: String, mappingsFile: String, configFile: String): Unit =
    try new QueryRunner(engine).run(queryFile, mappingsFile, configFile)
    catch {
      case e: SquerallException => fail(s"ERROR: ${e.getMessage}")
    }

  private def fail(message: String): Unit = {
    System.err.println(message)
    sys.exit(1)
  }
}
