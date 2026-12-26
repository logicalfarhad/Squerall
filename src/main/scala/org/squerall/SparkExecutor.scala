package org.squerall

import org.apache.hadoop.fs.Path
import org.apache.spark.sql.{AnalysisException, DataFrame, Row, SaveMode, SparkSession}
import org.squerall.plan.{Plan, PlanBuilder, SparkDialect, SqlWriter}

import scala.collection.mutable

/** @param outputPath where to write all the results, in JSON format. Without it, they are only printed */
class SparkExecutor(sparkUri: String, outputPath: Option[String]) extends Engine with Logging {

  // TODO: set the config that a relevant data source may require
  private lazy val spark: SparkSession = SparkSession.builder.master(sparkUri).appName("Squerall").getOrCreate

  override def prepare(): Unit = {
    spark
    outputPath.foreach(checkOverwritable)
  }

  override def compile(query: String, transformations: Seq[JoinTransformation], mapper: Mapper): () => Results = {
    val plan = new PlanBuilder(mapper.findDataSources).build(QueryAnalyser.parse(query), transformations)
    () => run(dataOf(plan))
  }

  /** Reads each source as a view, for the SQL of the plan to use them */
  private def dataOf(plan: Plan): DataFrame = {
    val views = mutable.LinkedHashMap.empty[(String, String), String]

    def viewOf(source: DataSource): String = views.getOrElseUpdate((source.sourceType, source.path), {
      val view = s"squerall_source_${views.size + 1}"
      logger.info(s"Reading [${source.path}] of type [${source.sourceType}] as $view")
      Connector.of(source).read(source, spark).createOrReplaceTempView(view)
      view
    })

    try {
      val sql = new SqlWriter(SparkDialect, viewOf).write(plan)
      logger.info(s"\nQuery:\n$sql")
      spark.sql(sql)
    } catch {
      case e: AnalysisException => throw new SquerallException(
        "There is a mismatch between the mappings, query and/or data. " +
          "Examples: Check `rml:reference` references a correct attribute, or if you have transformations, " +
          s"Check `rml:logicalSource` is the same between the TripleMap and the FunctionMap. Returned error is:\n$e", e)
    }
  }

  /** Executes the query, only once, until its last result */
  def run(data: DataFrame): Results = outputPath match {
    case Some(path) =>
      data.coalesce(1).write.mode(SaveMode.Overwrite)
        .option("mapreduce.fileoutputcommitter.marksuccessfuljobs", "false")
        .json(path)

      // Read the results back instead of executing the query again
      val written = spark.read.schema(data.schema).json(path)
      resultsOf(data, written.count(), written.take(Results.MaxShown))
    case None =>
      val rows = data.collect()
      resultsOf(data, rows.length, rows.take(Results.MaxShown))
  }

  private def resultsOf(data: DataFrame, countRows: => Long, firstRows: => Array[Row]): Results =
    new Results(data.columns, countRows, firstRows.map(_.toSeq))

  /** Writing replaces the whole output directory, so only accept one that is new, empty or holds previous results */
  private def checkOverwritable(path: String): Unit = {
    val output = new Path(path)
    val fs = output.getFileSystem(spark.sparkContext.hadoopConfiguration)

    def isPreviousOutput: Boolean = fs.getFileStatus(output).isDirectory && fs.listStatus(output).forall(file => {
      val name = file.getPath.getName
      file.isFile && (name == "_SUCCESS" || name.matches("part-.*\\.json") || name.matches("\\..*\\.crc"))
    })

    if (fs.exists(output) && !isPreviousOutput)
      throw new SquerallException(s"Output path '$path' holds other files than previous results, refusing to overwrite it")
  }
}
