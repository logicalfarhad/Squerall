package org.squerall

import org.apache.jena.graph.{Node, Triple}
import org.apache.jena.riot.lang.LabelToNode
import org.apache.jena.riot.system.StreamRDFBase
import org.apache.jena.riot.{Lang, RDFParser, RiotException}
import org.apache.jena.vocabulary.{RDF, XSD}
import org.apache.spark.sql.functions._
import org.apache.spark.sql.{Column, DataFrame, SparkSession}

import scala.collection.mutable.ArrayBuffer

/** Reads N-Triples files as tables */
object NTriples {

  /**
   * Entities of a class, with their predicates as columns and their IRI as `id`. A column has arrays if any entity has
   * several values for it.
   *
   * All the IRIs, including the names of the columns, are written without http://
   */
  def read(path: String, cls: String, spark: SparkSession): DataFrame = {
    import spark.implicits._

    val triples = spark.read.textFile(path).flatMap(parse _).toDF("id", "predicate", "value", "datatype")
    val isType = $"predicate" === shorten(RDF.`type`.getURI)
    val entities = triples.where(isType && $"value" === shorten(cls)).select("id").distinct()
    val values = triples.where(!isType).join(entities, "id")

    // The schema depends on the data
    val predicates = values.groupBy("id", "predicate").agg(count("value").as("size"), collect_set("datatype").as("datatypes"))
      .groupBy("predicate").agg(max("size"), array_distinct(flatten(collect_list("datatypes"))))
      .as[(String, Long, Seq[String])].collect().sortBy(_._1)
    if (predicates.isEmpty) throw new SquerallException(s"'$path' has no entities of the class $cls")

    val columns = predicates.map { case (predicate, size, datatypes) =>
      val sqlType = sqlTypeOf(datatypes)
      val all = collect_list(when($"predicate" === predicate, $"value"))
      val column: Column = if (size > 1) all.cast(s"array<$sqlType>") else all.getItem(0).cast(sqlType)
      column.as(predicate)
    }
    values.groupBy("id").agg(columns.head, columns.tail: _*)
  }

  /** Subject, predicate, object and datatype of the object, which is empty for IRIs. Lines may be blank or comments */
  private def parse(line: String): Seq[(String, String, String, String)] = {
    val triples = ArrayBuffer.empty[(String, String, String, String)]
    val collect = new StreamRDFBase {
      override def triple(triple: Triple): Unit = {
        val value = triple.getObject
        triples += ((textOf(triple.getSubject), textOf(triple.getPredicate), textOf(value),
          if (value.isLiteral) value.getLiteralDatatypeURI else ""))
      }
    }

    try RDFParser.fromString(line).lang(Lang.NTRIPLES).labelToNode(LabelToNode.createUseLabelAsGiven()).parse(collect)
    catch {
      case e: RiotException => throw new SquerallException(s"Not valid N-Triples: $line", e)
    }
    triples
  }

  private def textOf(node: Node): String =
    if (node.isURI) shorten(node.getURI) else if (node.isLiteral) node.getLiteralLexicalForm else node.toString

  private def shorten(iri: String): String = iri.stripPrefix("http://")

  /** Type fitting all the values of a column */
  private def sqlTypeOf(datatypes: Seq[String]): String = {
    val numberTypes = datatypes.map(NumberType.of)
    if (numberTypes.forall(_.isDefined) && numberTypes.distinct.size == 1) numberTypes.head.get.sql
    else if (numberTypes.forall(_.isDefined)) NumberType.Double.sql
    else if (datatypes.forall(_ == XSD.xboolean.getURI)) "BOOLEAN"
    else if (datatypes.forall(_ == XSD.dateTime.getURI)) "TIMESTAMP"
    else "STRING"
  }
}
