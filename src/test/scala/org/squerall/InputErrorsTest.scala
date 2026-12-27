package org.squerall

import org.junit.Assert._
import org.junit.rules.TemporaryFolder
import org.junit.{Rule, Test}

import java.nio.file.{Files => JFiles}
import scala.annotation.meta.getter

/** Mistakes in the files of the user are explained, instead of failing with a stack trace */
class InputErrorsTest {

  @(Rule@getter) val folder = new TemporaryFolder

  private val Query = "SELECT ?l WHERE { ?p <http://ex.org/v/label> ?l }"
  private val Config = """{"sources": [{"source": "s", "entity": "Product", "options": {"keyspace": "db", "table": "product"}}]}"""
  private val Mappings =
    """@prefix rr: <http://www.w3.org/ns/r2rml#> .
      |@prefix rml: <http://semweb.mmlab.be/ns/rml#> .
      |@prefix nosql: <http://purl.org/db/nosql#> .
      |<#Product> rml:logicalSource [ rml:source "s"; nosql:store nosql:cassandra ];
      |  rr:subjectMap [ rr:template "http://ex.org/{id}" ];
      |  rr:predicateObjectMap [ rr:predicate <http://ex.org/v/label>; rr:objectMap [ rml:reference "label" ] ] .
      |""".stripMargin

  private def file(content: String): String = JFiles.write(folder.newFile.toPath, content.getBytes("UTF-8")).toString

  private def assertFails(reason: String, query: => String = file(Query), mappings: => String = file(Mappings), config: => String = file(Config)): Unit =
    try {
      new QueryRunner(new PrestoEngine("jdbc:presto://localhost:1")).run(query, mappings, config)
      fail(s"Should have failed: $reason")
    } catch {
      case e: SquerallException => assertTrue(s"Expected '$reason' in: ${e.getMessage}", e.getMessage.contains(reason))
    }

  @Test def explainsMissingFiles(): Unit = {
    assertFails("The query file 'absent' does not exist", query = "absent")
    assertFails("The mappings file 'absent' does not exist", mappings = "absent")
    assertFails("The config file 'absent' does not exist", config = "absent")
  }

  @Test def explainsInvalidFiles(): Unit = {
    assertFails("mappings file", mappings = file("@prefix rr: <x"))
    assertFails("is not valid JSON", config = file("{ nope"))
    assertFails("missing or invalid values: 'sources'", config = file("{}"))
    assertFails("/options", config = file("""{"sources": [{"source": "s", "entity": "Product"}]}"""))
  }

  @Test def explainsPredicatesMappedTwice(): Unit =
    assertFails("several times", mappings = file(Mappings.replace("] ] .",
      "] ];\n  rr:predicateObjectMap [ rr:predicate <http://ex.org/v/label>; rr:objectMap [ rml:reference \"alias\" ] ] .")))

  @Test def explainsMissingSettings(): Unit = {
    assertFails("missing in", config = file("""{"sources": []}"""))
    assertFails("needs the option 'keyspace'", config = file(Config.replace("keyspace", "other")))
    assertFails("has no database", mappings = file(Mappings.replace("nosql:cassandra", "nosql:jdbc")),
      config = file("""{"sources": [{"source": "s", "entity": "Product", "options": {"url": "jdbc:mysql://localhost:3306", "dbtable": "t"}}]}"""))
    assertFails("Presto failed") // Nothing else is wrong
  }
}
