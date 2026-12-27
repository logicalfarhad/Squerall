package org.squerall

import org.apache.spark.sql.{DataFrame, SparkSession}
import org.junit.Assert._
import org.junit.rules.TemporaryFolder
import org.junit.{Rule, Test}

import java.nio.file.{Files => JFiles}
import scala.annotation.meta.getter

class NTriplesTest {

  @(Rule@getter) val folder = new TemporaryFolder

  private val Xsd = "http://www.w3.org/2001/XMLSchema#"
  private val Ann =
    """<http://ex.org/1> <http://www.w3.org/1999/02/22-rdf-syntax-ns#type> <http://ex.org/v/Person> .
      |<http://ex.org/1> <http://ex.org/v/name> "Ann Lee" .
      |""".stripMargin

  private def read(triples: String): DataFrame = {
    val file = JFiles.write(folder.newFile.toPath, triples.getBytes("UTF-8"))
    NTriples.read(s"file://$file", "ex.org/v/Person", SparkSession.builder.master("local[2]").getOrCreate)
  }

  private def values(data: DataFrame): Seq[(String, Any)] = data.columns.toSeq.zip(data.collect().head.toSeq)

  @Test def readsTypedValues(): Unit = assertEquals(
    Seq("id" -> "ex.org/1", "ex.org/v/age" -> 5L, "ex.org/v/height" -> 1.7, "ex.org/v/knows" -> "ex.org/2", "ex.org/v/name" -> "Ann Lee",
      "ex.org/v/retired" -> false),
    values(read(Ann +
      s"""<http://ex.org/1> <http://ex.org/v/age> "5"^^<${Xsd}integer> .
         |<http://ex.org/1> <http://ex.org/v/height> "1.7"^^<${Xsd}double> .
         |<http://ex.org/1> <http://ex.org/v/retired> "false"^^<${Xsd}boolean> .
         |<http://ex.org/1> <http://ex.org/v/knows> <http://ex.org/2> .
         |""".stripMargin)))

  @Test def readsSeveralValuesAsArrays(): Unit = {
    val row = read(Ann +
      s"""<http://ex.org/1> <http://ex.org/v/age> "5"^^<${Xsd}int> .
         |<http://ex.org/1> <http://ex.org/v/age> "6"^^<${Xsd}int> .
         |""".stripMargin).collect().head
    assertEquals(Set(5L, 6L), row.getSeq[Long](1).toSet)
    assertEquals("Ann Lee", row.getString(2))
  }

  @Test def onlyReadsTheEntitiesOfTheClass(): Unit = {
    val data = read(
      s"""# Ann is also something else, and Bob has no class
         |
         |$Ann
         |<http://ex.org/1> <http://www.w3.org/1999/02/22-rdf-syntax-ns#type> <http://ex.org/v/Zebra> .
         |<http://ex.org/9> <http://ex.org/v/name> "Bob" .
         |""".stripMargin)
    assertEquals(1, data.count())
    assertEquals(Seq("id" -> "ex.org/1", "ex.org/v/name" -> "Ann Lee"), values(data))
  }

  @Test def readsQuotesInValues(): Unit =
    assertEquals("Ann \"A\" Lee", values(read(Ann.replace("Ann Lee", "Ann \\\"A\\\" Lee"))).last._2)

  @Test def answersQueries(): Unit = {
    def file(name: String, content: String): String =
      JFiles.write(folder.newFile(name).toPath, content.getBytes("UTF-8")).toString

    val data = "file://" + file("people.nt", Ann)
    val mappings = file("mappings.ttl",
      s"""@prefix rr: <http://www.w3.org/ns/r2rml#> .
         |@prefix rml: <http://semweb.mmlab.be/ns/rml#> .
         |@prefix nosql: <http://purl.org/db/nosql#> .
         |<#Person> rml:logicalSource [ rml:source "$data"; nosql:store nosql:rdf ];
         |  rr:subjectMap [ rr:template "http://{id}"; rr:class <http://ex.org/v/Person> ];
         |  rr:predicateObjectMap [ rr:predicate <http://ex.org/v/name>; rr:objectMap [ rml:reference "ex.org/v/name" ] ] .
         |""".stripMargin)
    val config = file("config",
      s"""{"sources": [{"source": "$data", "entity": "Person", "options": {"class": "http://ex.org/v/Person"}}]}""")
    val query = file("query", "SELECT ?p ?n WHERE { ?p a <http://ex.org/v/Person> ; <http://ex.org/v/name> ?n }")

    val output = new java.io.ByteArrayOutputStream
    Console.withOut(output)(new QueryRunner(new SparkEngine("local[2]", None)).run(query, mappings, config))
    assertTrue(output.toString, output.toString.contains("[ex.org/1,Ann Lee]"))
  }

  @Test def failsWithoutEntities(): Unit =
    try {
      read("<http://ex.org/9> <http://ex.org/v/name> \"Bob\" .\n")
      fail("Should have failed")
    } catch {
      case e: SquerallException => assertTrue(e.getMessage, e.getMessage.contains("no entities"))
    }
}
