package org.squerall

import org.apache.jena.datatypes.xsd.XSDDatatype
import org.apache.jena.query.{QueryExecutionFactory, QueryFactory}
import org.apache.jena.rdf.model.{Model, ModelFactory, RDFNode}
import org.apache.jena.vocabulary.RDF
import org.apache.spark.sql.DataFrame
import org.junit.Assert._
import org.junit.rules.TemporaryFolder
import org.junit.{Rule, Test}

import java.nio.file.{Files => JFiles}
import scala.annotation.meta.getter
import scala.collection.JavaConverters._
import scala.util.Try

/**
 * Runs the same queries on Squerall, over CSV files, and on Jena, over the RDF that these files stand for. Jena follows
 * the SPARQL specification, so both have to return the same rows.
 *
 * Differences that are known are tests too, so that fixing one, or changing it by accident, does not go unnoticed.
 */
class JenaComparisonTest {

  import JenaComparisonTest._

  @(Rule@getter) val folder = new TemporaryFolder

  private def write(name: String, content: String): String =
    JFiles.write(folder.getRoot.toPath.resolve(name), content.getBytes("UTF-8")).toString

  private def onSquerall(query: String, reduceIris: Boolean = true): Seq[Seq[String]] = {
    def uri(table: Table) = s"file://${folder.getRoot}/${table.name}"

    Tables.foreach(table => write(table.name, table.csv))
    val mappings = write("mappings.ttl", MappingPrefixes + Tables.map(table => table.mapping(uri(table))).mkString)
    val config = write("config", Tables.map(table =>
      s"""{"type": "csv", "options": {"header": "true"}, "source": "${uri(table)}", "entity": "${table.name}"}"""
    ).mkString("""{"sources": [""", ",", "]}"))

    var rows = Seq.empty[Seq[String]]
    val engine = new SparkEngine("local[1]", None) {
      override def run(data: DataFrame): Results = {
        val collected = data.collect().toSeq.map(_.toSeq)
        rows = collected.map(_.map(value => if (value == null) Missing else if (reduceIris) normalize(idOf(value.toString)) else value.toString))
        new Results(data.columns, collected.size, collected)
      }
    }
    new QueryRunner(engine).run(write("query", query), mappings, config)
    rows
  }

  private def onJena(query: String): Seq[Seq[String]] = {
    val execution = QueryExecutionFactory.create(QueryFactory.create(query), Graph)
    try {
      val results = execution.execSelect()
      val variables = results.getResultVars.asScala.toList
      results.asScala.toList.map(row => variables.map(variable => Option(row.get(variable)).fold(Missing)(show)))
    } finally execution.close()
  }

  /** Order only matters if the query sorts */
  private def comparable(query: String, rows: Seq[Seq[String]]): Seq[Seq[String]] =
    if (query.contains("ORDER BY")) rows else rows.sortBy(_.mkString("|"))

  private def assertSame(query: String): Unit = {
    val full = QueryPrefix + query
    val expected = comparable(query, onJena(full))
    assertTrue(s"Compares nothing: $query", expected.nonEmpty)
    assertEquals(query, expected, comparable(query, onSquerall(full)))
  }

  private def assertKnownDifference(query: String)(squerall: Seq[String]*)(jena: Seq[String]*): Unit = {
    val full = QueryPrefix + query
    assertEquals(s"Jena: $query", jena, comparable(query, onJena(full)))
    assertEquals(s"Squerall: $query", squerall, comparable(query, onSquerall(full)))
  }

  // Same results

  @Test def selects(): Unit = {
    assertSame("SELECT ?l ?v WHERE { ?p a ex:Product ; ex:label ?l ; ex:value ?v }")
    assertSame("SELECT ?p ?l WHERE { ?p ex:label ?l }")
  }

  @Test def filters(): Unit = {
    assertSame("SELECT ?l WHERE { ?p ex:label ?l ; ex:value ?v . FILTER(?v > 5) }")
    assertSame("SELECT ?l WHERE { ?p ex:label ?l ; ex:value ?v . FILTER(?v >= 5) FILTER(?v != 10) }")
    assertSame("SELECT ?v WHERE { ?p ex:label ?l ; ex:value ?v . FILTER(?l = \"Driller's\") }")
  }

  @Test def combinesConditions(): Unit = {
    def assertFilter(condition: String): Unit =
      assertSame(s"SELECT ?l WHERE { ?p ex:label ?l ; ex:value ?v ; ex:country ?c . FILTER($condition) }")

    assertFilter("?v > 5 && ?v < 20")
    assertFilter("?v = 5 || ?v = 20")
    assertFilter("!(?v = 5)")
    assertFilter("5 < ?v")
    assertFilter("?c = \"DE\" && ?v = 5 || ?c = \"FR\" && !(?v = 9)")
    assertFilter("(?c = \"DE\" || ?v = 20) && ?v != 5")
    assertFilter("!regex(?l, \"%o%\") || ?v = 5")
    assertFilter("?l != 'a\"b' && ?l != 'a\\\\' && ?l != 'Driller\\'s'")
  }

  @Test def comparesVariables(): Unit = {
    assertSame("SELECT ?l WHERE { ?p ex:label ?l ; ex:producer ?m ; ex:altProducer ?a . FILTER(?m = ?a) }")
    assertSame("SELECT ?l WHERE { ?p ex:label ?l ; ex:producer ?m ; ex:altProducer ?a . FILTER(?m != ?a) }")
    assertSame("SELECT ?l ?n WHERE { ?p ex:label ?l ; ex:producer ?m . ?m a ex:Producer ; ex:name ?n . FILTER(?l < ?n) }")
  }

  @Test def conditionsOnMissingValues(): Unit = {
    // Comments may be missing. Being neither equal nor different, only the other condition counts
    assertSame("SELECT ?l WHERE { ?p ex:label ?l ; ex:comment ?c . FILTER(!(?c = \"Shiny\")) }")
    assertSame("SELECT ?l WHERE { ?p ex:label ?l ; ex:comment ?c . FILTER(?c != \"Shiny\" && ?l != \"Bolt\") }")
  }

  @Test def leavesOutRowsWithMissingValues(): Unit = {
    assertSame("SELECT ?l ?c WHERE { ?p ex:label ?l ; ex:comment ?c }")
    assertSame("SELECT ?l WHERE { ?p ex:label ?l ; ex:comment ?c }")
    assertSame("SELECT ?l WHERE { ?p ex:label ?l ; ex:rating ?r }")
    assertSame("SELECT ?r WHERE { ?p ex:rating ?r } ORDER BY ?r LIMIT 1")
    assertSame("SELECT ?t ?l WHERE { ?r ex:title ?t ; ex:product ?p . ?p ex:label ?l ; ex:comment ?c }")
    assertSame("SELECT ?c (COUNT(?l) AS ?n) WHERE { ?p ex:country ?c ; ex:label ?l ; ex:rating ?r } GROUP BY ?c")
    assertSame("SELECT DISTINCT ?c WHERE { ?p ex:country ?c ; ex:rating ?r }")
  }

  @Test def comparesNumbers(): Unit = {
    assertSame("SELECT ?v WHERE { ?p ex:value ?v } ORDER BY ?v")
    assertSame("SELECT ?w WHERE { ?p ex:weight ?w } ORDER BY DESC(?w) LIMIT 3")
    assertSame("SELECT ?c (MAX(?v) AS ?m) (MIN(?w) AS ?n) WHERE { ?p ex:country ?c ; ex:value ?v ; ex:weight ?w } GROUP BY ?c ORDER BY ?c")
    assertSame("SELECT ?c (SUM(?w) AS ?s) (AVG(?w) AS ?a) WHERE { ?p ex:country ?c ; ex:weight ?w } GROUP BY ?c")
    assertSame("SELECT ?l WHERE { ?p ex:label ?l ; ex:value ?v ; ex:weight ?w . FILTER(?v < ?w) }")
    assertSame("SELECT ?l WHERE { ?p ex:label ?l ; ex:weight ?w . FILTER(?w > 5) }")
    assertSame("SELECT ?l WHERE { ?p ex:label ?l ; ex:weight 5.5 }")
    assertSame("SELECT ?l WHERE { ?p ex:label ?l ; ex:value ?v . FILTER(?v < 9.5) }")
  }

  @Test def comparesUntypedValuesWithNumbersAsNumbers(): Unit = {
    Seq("?u > 5", "5.5 = ?u", "?u != 9 && ?u < 20", "!(?u < 9.5)", "?u >= ?v").foreach(condition =>
      assertSame(s"SELECT ?l WHERE { ?p ex:label ?l ; ex:untyped ?u ; ex:value ?v . FILTER($condition) }"))
    assertSame("SELECT ?l WHERE { ?p ex:label ?l ; ex:untyped 10 }")
  }

  @Test def joinsOnlyTheSameIris(): Unit = {
    // Person 100 is not producer 100
    assertSame("SELECT ?l ?n WHERE { ?p ex:label ?l ; ex:producer ?m . ?m ex:name ?n }")
    assertSame("SELECT ?t ?l ?n WHERE { ?r ex:title ?t ; ex:product ?p . ?p ex:label ?l ; ex:producer ?m . ?m ex:name ?n }")
    // Owned by producers or by people
    assertSame("SELECT ?x ?n WHERE { ?o ex:owner ?x . ?x ex:name ?n }")
    assertSame("SELECT ?o ?n WHERE { ?o ex:owner ?x . ?x ex:name ?n }")
    assertSame("SELECT ?n WHERE { ?o ex:owner ?x . ?x a ex:Person ; ex:name ?n }")
    assertSame("SELECT ?n WHERE { ?o a ex:Shop ; ex:owner ?x . ?x ex:name ?n }")
    assertSame("SELECT ?x (COUNT(?o) AS ?c) WHERE { ?o ex:owner ?x } GROUP BY ?x")
  }

  @Test def filtersIris(): Unit = {
    val product = "?p ex:label ?l ; ex:producer ?m ; ex:altProducer ?a"
    assertSame(s"SELECT ?l WHERE { $product . FILTER(?m = <${iri("Producer", "100")}>) }")
    assertSame(s"SELECT ?l WHERE { $product . FILTER(<${iri("Producer", "100")}> != ?m) }")
    assertSame(s"SELECT ?l WHERE { $product . FILTER(?m != <${iri("Person", "100")}>) }")
    assertSame(s"""SELECT ?l WHERE { $product . FILTER(?m = <${iri("Person", "100")}> || ?l = "Bolt") }""")
    assertSame(s"SELECT ?l WHERE { $product . FILTER(?p = <${iri("Product", "2")}>) }")
    assertSame(s"SELECT ?l WHERE { $product . FILTER(?p != ?m && ?m != ?a) }")
    assertSame(s"SELECT ?n WHERE { ?x ex:name ?n . FILTER(?x = <${iri("Person", "100")}>) }")
    assertSame(s"SELECT ?n WHERE { ?x ex:name ?n . FILTER(?x != <${iri("Person", "100")}>) }")
    assertSame("SELECT ?l ?n WHERE { ?s a ex:Shop ; ex:label ?l ; ex:owner ?x ; ex:supplier ?m . ?x ex:name ?n . FILTER(?x != ?m) }")
    assertSame("SELECT ?n WHERE { ?o ex:owner ?x ; ex:supplier ?m . ?m a ex:Producer ; ex:name ?n . FILTER(?x = ?m) }")
  }

  @Test def filtersEncodedIris(): Unit = {
    val encoded = iri("Person", "a%20b")
    assertSame(s"SELECT ?n WHERE { ?x ex:name ?n . FILTER(?x = <$encoded>) }")
    assertSame(s"SELECT ?n WHERE { ?x ex:name ?n . FILTER(?x != <$encoded>) }")
    assertSame(s"SELECT ?n WHERE { ?x ex:name ?n . FILTER(?x != <http://elsewhere.org/1>) }")
    assertSame(s"SELECT ?n WHERE { ?x a ex:Person ; ex:name ?n . FILTER(?x = <$encoded>) }")
    assertSame(s"SELECT ?n WHERE { <$encoded> ex:name ?n }")
  }

  @Test def scalesIdsAsIntegers(): Unit = {
    val scaled = "SELECT ?t ?p WHERE { ?r ex:title ?t ; ex:product ?p . ?p ex:label ?l . FILTER(?p = <" + iri("Product", "2") + ">) TRANSFORM(?r?p.l.scl(+1)) }"
    assertEquals(Seq(Seq("Bad", "2"), Seq("Good", "2")), comparable(scaled, onSquerall(QueryPrefix + scaled, reduceIris = false)))
  }

  @Test def constantIris(): Unit = {
    assertSame(s"SELECT ?l ?v WHERE { <${iri("Product", "2")}> ex:label ?l ; ex:value ?v }")
    assertSame(s"SELECT ?l WHERE { ?p ex:label ?l ; ex:producer <${iri("Producer", "100")}> }")
    assertSame(s"SELECT ?n WHERE { <${iri("Product", "1")}> ex:producer ?m . ?m ex:name ?n }")
    assertSame(s"SELECT ?n WHERE { <${iri("Person", "100")}> ex:name ?n }")
    assertSame(s"SELECT ?o WHERE { ?o ex:owner <${iri("Person", "100")}> }")
    assertSame(s"SELECT ?t WHERE { ?r ex:title ?t ; ex:product ?p . ?p ex:producer <${iri("Producer", "102")}> }")
  }

  @Test def returnsNothingIfIrisNeverMatch(): Unit = {
    def assertEmpty(pattern: String): Unit = assertKnownDifference(s"SELECT ?l WHERE { ?p ex:label ?l ; ex:producer ?m . $pattern }")()()

    assertEmpty("?m a ex:Person ; ex:name ?n")
    assertEmpty(s"FILTER(?m = <${iri("Person", "100")}>)")
    assertEmpty(s"FILTER(?p = ?m)")
    assertEmpty(s"?p ex:altProducer <${iri("Person", "100")}>")
    assertEmpty(s"?p ex:altProducer <http://elsewhere.org/100>")
  }

  @Test def constantObjects(): Unit = {
    assertSame("SELECT ?l WHERE { ?p ex:label ?l ; ex:country \"DE\" }")
    assertSame("SELECT ?l WHERE { ?p ex:label ?l ; ex:value 10 }")
    assertSame("SELECT ?t ?l WHERE { ?r ex:title ?t ; ex:product ?p . ?p ex:label ?l ; ex:country \"DE\" ; ex:value 5 }")
    assertSame("SELECT ?t WHERE { ?r ex:title ?t ; ex:product ?p . ?p ex:producer ?m . ?m a ex:Producer ; ex:name \"Acme\" }")
  }

  @Test def filtersGroups(): Unit = {
    def assertHaving(modifiers: String, select: String = "?m (COUNT(?l) AS ?n)"): Unit =
      assertSame(s"SELECT $select WHERE { ?p ex:label ?l ; ex:value ?v ; ex:producer ?m } GROUP BY ?m $modifiers")

    assertHaving("HAVING (COUNT(?l) > 1)")
    assertHaving("HAVING (?n = 1)")
    assertHaving("HAVING (SUM(?v) > 9 && COUNT(?l) < 2)")
    assertHaving("HAVING (SUM(?v) > 9) ORDER BY DESC(COUNT(?l))")
    assertHaving("HAVING (COUNT(?l) = 1)", "?m")
    assertHaving("ORDER BY DESC(SUM(?v))", "?m (COUNT(?l) AS ?n)")
    assertHaving("HAVING (COUNT(?l) > 1)", "(COUNT(?l) AS ?n) (COUNT(?l) AS ?o) ?m")
  }

  @Test def joins(): Unit = {
    assertSame("SELECT ?l ?n WHERE { ?p ex:label ?l ; ex:producer ?m . ?m a ex:Producer ; ex:name ?n }")
    assertSame("SELECT ?t ?l ?n WHERE { ?r ex:title ?t ; ex:product ?p . ?p ex:label ?l ; ex:producer ?m . ?m a ex:Producer ; ex:name ?n }")
  }

  @Test def returnsJoinedVariablesOnce(): Unit = {
    assertSame("SELECT ?m ?n WHERE { ?p ex:label ?l ; ex:producer ?m . ?m a ex:Producer ; ex:name ?n }")
    assertSame("SELECT * WHERE { ?p ex:label ?l ; ex:producer ?m . ?m a ex:Producer ; ex:name ?n }")
    assertSame("SELECT * WHERE { ?p ex:label \"Bolt\" ; ex:value ?v }") // The constant is not a column
  }

  @Test def joinsSeveralStarsWithTheSame(): Unit =
    assertSame("SELECT ?l ?t ?n WHERE { ?r ex:product ?p ; ex:title ?t . ?m a ex:Producer ; ex:name ?n . ?p ex:producer ?m ; ex:label ?l . ?s ex:product ?p ; ex:title ?u }")

  @Test def distinguishesVariablesByCase(): Unit =
    assertSame("SELECT ?n ?N WHERE { ?p ex:label ?n ; ex:country ?N . FILTER(?N = \"DE\") }")

  @Test def joinsTheSameStarsTwice(): Unit =
    assertSame("SELECT ?l ?n WHERE { ?p ex:label ?l ; ex:producer ?m ; ex:altProducer ?m . ?m a ex:Producer ; ex:name ?n }")

  @Test def unitesSources(): Unit =
    assertSame("SELECT ?n WHERE { ?x ex:name ?n }") // Of producers and of people

  @Test def sortsAndLimits(): Unit = {
    assertSame("SELECT ?l WHERE { ?p ex:label ?l } ORDER BY DESC(?l) LIMIT 2")
    assertSame("SELECT DISTINCT ?c WHERE { ?p ex:country ?c } ORDER BY ?c")
    assertSame("SELECT ?l WHERE { ?p ex:label ?l ; ex:code ?c } ORDER BY ?c")
  }

  @Test def aggregates(): Unit = {
    assertSame("SELECT ?c (COUNT(?l) AS ?n) WHERE { ?p ex:country ?c ; ex:label ?l } GROUP BY ?c")
    assertSame("SELECT (COUNT(?l) AS ?n) ?c WHERE { ?p ex:country ?c ; ex:label ?l } GROUP BY ?c ORDER BY ?c")
    assertSame("SELECT ?c (COUNT(?l) AS ?n) WHERE { ?p ex:country ?c ; ex:label ?l } GROUP BY ?c ORDER BY DESC(?n) ?c")
    assertSame("SELECT DISTINCT (COUNT(?l) AS ?n) WHERE { ?p ex:country ?c ; ex:label ?l } GROUP BY ?c")
    assertSame("SELECT ?c (SUM(?v) AS ?s) (AVG(?v) AS ?a) WHERE { ?p ex:country ?c ; ex:value ?v } GROUP BY ?c")
  }

  // Known differences, see docs/query-plan-design.md

  @Test def comparesNumbersWithoutTypeAsTheSourceDoes(): Unit = {
    // CSV files only have text, unless the mappings declare a type
    assertKnownDifference("SELECT ?u WHERE { ?p ex:untyped ?u } ORDER BY ?u")(
      Seq("10"), Seq("20"), Seq("5.5"), Seq("9"))(
      Seq("5.5"), Seq("9"), Seq("10"), Seq("20"))
  }

  @Test def leavesOutValuesThatDoNotFitTheirType(): Unit =
    assertKnownDifference("SELECT ?l ?s WHERE { ?p ex:label ?l ; ex:size ?s }")(
      Seq("Anvil", "7"), Seq("Bolt", "3"), Seq("Crate", "1"))(
      Seq("Anvil", "7"), Seq("Bolt", "3"), Seq("Crate", "1"), Seq("Driller's", "large"))

  @Test def comparesOnlyTheIdsOfReferencesWithoutTemplate(): Unit = {
    // Person 100 is not producer 100
    assertKnownDifference("SELECT ?l ?n WHERE { ?p ex:label ?l ; ex:maker ?m . ?m ex:name ?n . FILTER(?l = \"Bolt\") }")(
      Seq("Bolt", "Acme"), Seq("Bolt", "Ann"))(
      Seq("Bolt", "Acme"))
    assertKnownDifference("SELECT ?l WHERE { ?p ex:label ?l ; ex:maker ?m . FILTER(?m = 101) }")(
      Seq("Anvil"))()
  }

  @Test def returnsIdsOrWholeIris(): Unit = {
    def returned(query: String): Set[String] = onSquerall(QueryPrefix + query, reduceIris = false).map(_.head).toSet

    assertEquals(Set("100", "101", "102"), returned("SELECT ?m WHERE { ?m a ex:Producer ; ex:name ?n }"))
    // IDs would not tell producers and people apart
    assertEquals(Set(iri("Producer", "100"), iri("Producer", "101"), iri("Producer", "102"), iri("Person", "100"), iri("Person", "7"), iri("Person", "a b")),
      returned("SELECT ?x WHERE { ?x ex:name ?n }"))
  }

}

object JenaComparisonTest {

  private val Namespace = "http://ex.org/v/"
  private val QueryPrefix = s"PREFIX ex: <$Namespace> "
  private val MappingPrefixes =
    s"""@prefix ex: <$Namespace> .
       |@prefix rr: <http://www.w3.org/ns/r2rml#> .
       |@prefix rml: <http://semweb.mmlab.be/ns/rml#> .
       |@prefix nosql: <http://purl.org/db/nosql#> .
       |""".stripMargin

  private val Missing = "(missing)"

  private sealed trait Kind
  private case object Text extends Kind
  private case class Number(datatype: XSDDatatype) extends Kind
  /** Number whose type is missing in the mappings */
  private case object Untyped extends Kind
  private case class Reference(table: String) extends Kind
  /** Reference that the mappings give as a plain value, instead of an IRI */
  private case class PlainReference(table: String) extends Kind

  private def iri(table: String, id: String): String = s"http://ex.org/$table/$id"

  /** @param rows an ID followed by the value of each column, empty when it is missing */
  private case class Table(name: String, columns: Seq[(String, Kind)], rows: Seq[Seq[String]]) {

    def csv: String = (("id" +: columns.map(_._1)) +: rows).map(_.mkString(",")).mkString("", "\n", "\n")

    def mapping(uri: String): String = {
      val predicates = columns.map { case (column, kind) =>
        val value = kind match {
          case Number(datatype) => s"""rml:reference "$column"; rr:datatype <${datatype.getURI}>"""
          case Reference(table) => s"""rr:template "${iri(table, s"{$column}")}" """
          case _ => s"""rml:reference "$column" """
        }
        s"""rr:predicateObjectMap [ rr:predicate ex:$column; rr:objectMap [ $value ] ]"""
      }
      s"""<#$name> rml:logicalSource [ rml:source "$uri"; nosql:store nosql:csv ];
         |  rr:subjectMap [ rr:template "${iri(name, "{id}")}"; rr:class ex:$name ];
         |  ${predicates.mkString(";\n  ")} .
         |""".stripMargin
    }

    /** What the table means in RDF, where references are IRIs and numbers are typed */
    def addTo(model: Model): Unit =
      for (id +: values <- rows) {
        val subject = model.createResource(iri(name, id.replace(" ", "%20"))).addProperty(RDF.`type`, model.createResource(Namespace + name))
        for (((column, kind), value) <- columns.zip(values) if value.nonEmpty) {
          val node: RDFNode = kind match {
            case Text => model.createLiteral(value)
            case Number(datatype) => model.createTypedLiteral(value, datatype)
            case Untyped => model.createTypedLiteral(value, XSDDatatype.XSDdecimal)
            case Reference(table) => model.createResource(iri(table, value))
            case PlainReference(table) => model.createResource(iri(table, value))
          }
          subject.addProperty(model.createProperty(Namespace + column), node)
        }
      }
  }

  private val Tables = Seq(
    Table("Product",
      Seq("label" -> Text, "value" -> Number(XSDDatatype.XSDinteger), "weight" -> Number(XSDDatatype.XSDdecimal),
        "rating" -> Number(XSDDatatype.XSDdouble), "size" -> Number(XSDDatatype.XSDint), "untyped" -> Untyped,
        "code" -> Text, "country" -> Text, "comment" -> Text,
        "producer" -> Reference("Producer"), "altProducer" -> Reference("Producer"),
        "maker" -> PlainReference("Producer")),
      Seq(
        Seq("1", "Bolt", "5", "5.5", "4.5", "3", "5.5", "d", "DE", "Shiny", "100", "100", "100"),
        Seq("2", "Anvil", "10", "7.25", "", "7", "10", "c", "DE", "", "101", "100", "101"),
        Seq("3", "Crate", "20", "1", "10", "1", "20", "b", "FR", "", "100", "101", "100"),
        Seq("4", "Driller's", "9", "2.1", "", "large", "9", "a", "FR", "Sharp", "102", "102", "102"))),
    Table("Producer", Seq("name" -> Text), Seq(Seq("100", "Acme"), Seq("101", "Bosch"), Seq("102", "Cogs"))),
    Table("Person", Seq("name" -> Text), Seq(Seq("100", "Ann"), Seq("7", "Bob"), Seq("a b", "Cid"))),
    Table("Review", Seq("title" -> Text, "product" -> Reference("Product")),
      Seq(Seq("1", "Good", "1"), Seq("2", "Bad", "1"), Seq("3", "Fine", "4"))),
    // Owners are people in one table, and producers in the other
    Table("Shop", Seq("label" -> Text, "owner" -> Reference("Person"), "supplier" -> Reference("Producer")),
      Seq(Seq("21", "Corner", "100", "100"), Seq("22", "Market", "7", "101"))),
    Table("Outlet", Seq("owner" -> Reference("Producer"), "supplier" -> Reference("Producer")),
      Seq(Seq("31", "100", "100"), Seq("32", "102", "101"))))

  private lazy val Graph: Model = {
    val model = ModelFactory.createDefaultModel()
    Tables.foreach(_.addTo(model))
    model
  }

  /** IRIs are reduced to their ID, which is what Squerall returns unless it is ambiguous */
  private def idOf(value: String): String = if (value.startsWith("http://ex.org/")) value.split("/").last.replace("%20", " ") else value

  private def show(node: RDFNode): String =
    if (node.isResource) idOf(node.asResource.getURI) else normalize(node.asLiteral.getLexicalForm)

  /** The same number may be written in several ways, e.g. 15 and 15.0 */
  private def normalize(value: String): String =
    Try(new java.math.BigDecimal(value).stripTrailingZeros.toPlainString).getOrElse(value)
}
