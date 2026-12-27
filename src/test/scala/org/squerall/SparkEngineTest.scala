package org.squerall

import org.apache.spark.sql.functions.{col, udf}
import org.apache.spark.sql.{DataFrame, SparkSession}
import org.junit.Assert._
import org.junit.rules.TemporaryFolder
import org.junit.{Rule, Test}
import org.squerall.plan.PlanBuilder

import java.nio.file.{Files => JFiles}
import java.util.concurrent.atomic.AtomicInteger
import scala.annotation.meta.getter

class SparkEngineTest {

  @(Rule@getter) val folder = new TemporaryFolder

  /** Runs a query of 60 rows, counting how many times rows are computed */
  private def assertExecutedOnce(outputPath: Option[String]): Unit = {
    val engine = new SparkEngine("local[2]", outputPath)
    engine.prepare()
    SparkEngineTest.computed.set(0)

    val results = engine.run(SparkEngineTest.data)
    val first = results.first

    assertEquals(60, results.size)
    assertEquals(Results.MaxShown, first.size)
    assertEquals(Seq("value", "missing"), results.columns)
    assertEquals(Seq(0L, null), first.head)
    assertEquals(60, SparkEngineTest.computed.get)
  }

  @Test def executesOncePrinting(): Unit = assertExecutedOnce(None)

  @Test def executesOnceWriting(): Unit = assertExecutedOnce(Some(folder.getRoot.toPath.resolve("output").toString))

  @Test def namesColumnsAfterVariables(): Unit = {
    val file = folder.newFile("product.csv")
    JFiles.write(file.toPath, "id,label\n1,Bolt\n".getBytes("UTF-8"))
    val source = DataSource(s"file://$file", "csv", "id", Seq("<http://ex.org/v/label>" -> "label"), Nil, Map("header" -> "true"), "product")
    val engine = new SparkEngine("local[2]", None)
    def run(query: String, source: DataSource): Results = engine.compile(new PlanBuilder((_, _) => Seq(source)).build(query))()

    val results = run("SELECT ?l (COUNT(?p) AS ?n) WHERE { ?p <http://ex.org/v/label> ?l } GROUP BY ?l", source)
    assertEquals(Seq("l", "n"), results.columns)
    assertEquals(Seq(Seq("Bolt", 1L)), results.first)

    try {
      run("SELECT ?p WHERE { ?p <http://ex.org/v/label> ?l }", source.copy(idAttribute = "missing"))
      fail("Should have failed")
    } catch {
      case e: SquerallException => assertTrue(e.getMessage, e.getMessage.contains("mismatch"))
    }
  }

  @Test def refusesToOverwriteOtherFilesBeforeExecuting(): Unit = {
    folder.newFile("precious.txt")
    try {
      new SparkEngine("local[2]", Some(folder.getRoot.toString)).prepare()
      fail("Should have been refused")
    } catch {
      case e: SquerallException => assertTrue(e.getMessage, e.getMessage.contains("refusing to overwrite"))
    }
  }
}

object SparkEngineTest {

  /** Spark runs in this same JVM */
  val computed = new AtomicInteger

  private def data: DataFrame = {
    val count = udf((value: Long) => { computed.incrementAndGet(); value }).asNondeterministic()
    SparkSession.active.range(60).select(count(col("id")).as("value")).selectExpr("value", "cast(null AS string) AS missing")
  }
}
