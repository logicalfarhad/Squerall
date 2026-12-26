package org.squerall.plan

import org.apache.jena.query.QueryFactory
import org.junit.Assert._
import org.junit.Test
import org.squerall.Transformation.{Scale, ToInt}
import org.squerall.{DataSource, Files, JoinTransformation, MappedFunction, Mapper, SquerallException}

import java.io.File

class PlanBuilderTest {

  private val Namespace = "http://ex.org/v/"

  private def source(name: String, attributes: Seq[String], functions: Seq[MappedFunction] = Nil): DataSource =
    DataSource(name, "csv", "id", attributes.map(attribute => s"<$Namespace$attribute>" -> attribute), functions, Map.empty, name)

  private val Product = source("product", Seq("label", "value", "producer", "altProducer"))
  private val Producer = source("producer", Seq("name"))

  private def build(query: String, sources: Seq[DataSource] = Seq(Product, Producer)): Plan = {
    val (sparql, transformations) = JoinTransformation.extract(s"PREFIX ex: <$Namespace> $query")
    new PlanBuilder((_, pairs) => sources.filter(source =>
      pairs.map(_._1).filter(_ != "a").subsetOf(source.attributes.map(_._1).toSet)))
      .build(QueryFactory.create(sparql), transformations)
  }

  private def v(name: String): Variable = Variable(name)

  private def scan(source: DataSource, columns: (String, String)*): Scan =
    Scan(source, columns.map { case (variable, attribute) => Column(v(variable), attribute) })

  private val Labels = scan(Product, "p" -> "id", "l" -> "label")
  private val Names = scan(Producer, "m" -> "id", "n" -> "name")
  private val Values = scan(Product, "p" -> "id", "l" -> "label", "v" -> "value")

  @Test def readsStars(): Unit =
    assertEquals(Project(Labels, Seq(v("l"))), build("SELECT ?l WHERE { ?p a ex:product ; ex:label ?l }"))

  @Test def filters(): Unit = {
    assertEquals(
      Project(Filter(Filter(Values, Comparison(v("v"), Comparison.Greater, NumberConstant(4))), Like(v("l"), "%ol%")), Seq(v("l"))),
      build("SELECT ?l WHERE { ?p ex:label ?l ; ex:value ?v . FILTER(?v > 4) FILTER regex(?l, \"%ol%\") }"))
    assertEquals(
      Project(Filter(Labels, Comparison(v("l"), Comparison.NotEqual, TextConstant("Driller's"))), Seq(v("l"))),
      build("SELECT ?l WHERE { ?p ex:label ?l . FILTER(?l != \"Driller's\") }"))
  }

  @Test def filtersBetweenTriplesOfTheSameStar(): Unit =
    assertEquals(
      Project(Filter(Values, Comparison(v("l"), Comparison.Equal, TextConstant("Bolt"))), Seq(v("v"))),
      build("SELECT ?v WHERE { ?p ex:label ?l . FILTER(?l = \"Bolt\") ?p ex:value ?v }"))

  @Test def joinsOnSharedVariables(): Unit = {
    val plan = build("SELECT ?l ?n WHERE { ?p ex:label ?l ; ex:producer ?m . ?m ex:name ?n }")
    val join = Join(scan(Product, "p" -> "id", "l" -> "label", "m" -> "producer"), Names)
    assertEquals(Project(join, Seq(v("l"), v("n"))), plan)
    assertEquals(Seq(v("m")), join.on)
    assertEquals(Seq("p", "l", "m", "n").map(v), join.variables)
  }

  @Test def comparesPredicatesHavingTheSameObject(): Unit =
    assertEquals(
      Project(Join(
        Filter(scan(Product, "p" -> "id", "m" -> "producer", "m.1" -> "altProducer"), Comparison(v("m"), Comparison.Equal, v("m.1"))),
        Names), Seq(v("n"))),
      build("SELECT ?n WHERE { ?p ex:producer ?m ; ex:altProducer ?m . ?m ex:name ?n }"))

  @Test def unitesSources(): Unit = {
    val person = source("person", Seq("name"))
    assertEquals(
      Project(Union(Seq(Names, scan(person, "m" -> "id", "n" -> "name"))), Seq(v("n"))),
      build("SELECT ?n WHERE { ?m ex:name ?n }", Seq(Product, Producer, person)))
  }

  @Test def sortsAndLimits(): Unit = {
    val keys = Seq(SortKey(v("l"), ascending = true), SortKey(v("p"), ascending = false))
    assertEquals(
      Limit(Project(Sort(Labels, keys), Seq(v("l"))), 3),
      build("SELECT ?l WHERE { ?p ex:label ?l } ORDER BY ?l DESC(?p) LIMIT 3"))
  }

  @Test def sortsAfterRemovingDuplicates(): Unit =
    assertEquals(
      Limit(Sort(Distinct(Project(Labels, Seq(v("l")))), Seq(SortKey(v("l"), ascending = true))), 3),
      build("SELECT DISTINCT ?l WHERE { ?p ex:label ?l } ORDER BY ?l LIMIT 3"))

  @Test def aggregates(): Unit =
    assertEquals(
      Project(Sort(
        Aggregate(Values, Seq(v("l")), Seq(
          AggregateColumn(v("c"), "count", v("p")), AggregateColumn(v("s"), "sum", v("v")), AggregateColumn(v("t"), "sum", v("v")))),
        Seq(SortKey(v("l"), ascending = true))),
        Seq("c", "l", "s", "t").map(v)),
      build("SELECT (COUNT(?p) AS ?c) ?l (SUM(?v) AS ?s) (SUM(?v) AS ?t) WHERE { ?p ex:label ?l ; ex:value ?v } GROUP BY ?l ORDER BY ?l"))

  private val Joined = "SELECT ?n WHERE { ?p ex:producer ?m . ?m ex:name ?n "

  @Test def transformsJoins(): Unit = {
    def plan(left: DataSource, onLeft: Seq[org.squerall.Transformation], onRight: Seq[org.squerall.Transformation]): Plan =
      Project(Join(
        Scan(left, Seq(Column(v("p"), "id"), Column(v("m"), "producer", onLeft))),
        Scan(Producer, Seq(Column(v("m"), "id", onRight), Column(v("n"), "name")))), Seq(v("n")))

    assertEquals(plan(Product, Seq(ToInt, Scale('+', 1)), Nil), build(s"$Joined TRANSFORM(?p?m.l.toInt.scl(+1)) }"))
    assertEquals(plan(Product, Nil, Seq(Scale('+', 1))), build(s"$Joined TRANSFORM(?p?m.r.scl(+1)) }"))

    // Declared in the mappings
    val mapped = Product.copy(functions = Seq(MappedFunction(Some(s"<${Namespace}producer>"), "scl(+2)")))
    assertEquals(plan(mapped, Seq(Scale('+', 2)), Nil), build(s"$Joined TRANSFORM(?p?m.l.scl(+1)) }", Seq(mapped, Producer)))
    assertEquals(Project(scan(mapped, "p" -> "id", "m" -> "producer"), Seq(v("m"))),
      build("SELECT ?m WHERE { ?p ex:producer ?m }", Seq(mapped)))
  }

  private def assertRejected(query: String, reason: String): Unit =
    try {
      build(query)
      fail(s"Should have been rejected: $query")
    } catch {
      case e: SquerallException => assertTrue(s"Expected '$reason' in: ${e.getMessage}", e.getMessage.contains(reason))
    }

  @Test def rejectsWhatItCannotTranslate(): Unit = {
    assertRejected("SELECT ?l WHERE { ?p ex:label ?l . OPTIONAL { ?p ex:value ?v } }", "OPTIONAL")
    assertRejected("SELECT ?l ?n WHERE { ?p ex:label ?l . ?m ex:name ?n }", "no variable connects")
    assertRejected("SELECT ?l WHERE { ?p ex:label ?l } ORDER BY strlen(?l)", "ORDER BY")
    assertRejected("SELECT ?l WHERE { ?p ex:label ?l ; ex:value ?v . FILTER(?v < \"INF\"^^<http://www.w3.org/2001/XMLSchema#double>) }", "INF")
    assertRejected("SELECT ?l WHERE { ?p ex:label ?l ; ex:unknown ?u }", "No relevant source")
    assertRejected(s"$Joined TRANSFORM(?m?p.l.toInt) }", "the query has none")
    assertRejected(s"$Joined TRANSFORM(?p?m.l.toInt && ?p?m.l.scl(+1)) }", "Several transformations")
    assertRejected("SELECT ?n WHERE { ?p ex:producer ?m ; ex:altProducer ?m . ?m ex:name ?n TRANSFORM(?p?m.l.toInt) }", "several predicates")
  }

  @Test def translatesTheEvaluationQueries(): Unit = {
    val mapper = new Mapper("evaluation/input_files/mappings.ttl", "evaluation/input_files/config")
    val queries = new File("evaluation/input_files/queries").listFiles
    assertEquals(9, queries.length)
    queries.foreach(file => {
      val (sparql, transformations) = JoinTransformation.extract(Files.read(file.getPath))
      val query = QueryFactory.create(sparql)
      val plan = new PlanBuilder(mapper.findDataSources).build(query, transformations)
      assertEquals(file.getName, query.getResultVars.toArray.toSeq, plan.variables.map(_.name))
    })
  }
}
