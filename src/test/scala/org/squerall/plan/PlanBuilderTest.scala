package org.squerall.plan

import org.apache.jena.query.QueryFactory
import org.junit.Assert._
import org.junit.Test
import org.squerall.Transformation.{Prefix, Scale, ToInt, ToNumber}
import org.squerall.{DataSource, Files, IriTemplate, JoinTransformation, MappedFunction, Mapper, NumberType, SquerallException}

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
      .build(sparql, transformations)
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

  @Test def filtersByConstantObjects(): Unit =
    assertEquals(
      Project(Filter(Filter(
        scan(Product, "p" -> "id", "p.0" -> "label", "p.1" -> "value", "m" -> "producer"),
        Comparison(v("p.0"), Comparison.Equal, TextConstant("Bolt"))), Comparison(v("p.1"), Comparison.Equal, NumberConstant(5))),
        Seq(v("m"))),
      build("SELECT ?m WHERE { ?p ex:label \"Bolt\" ; ex:value 5 ; ex:producer ?m }"))

  @Test def combinesConditions(): Unit =
    assertEquals(
      Project(Filter(Values, Or(
        And(Comparison(v("v"), Comparison.Greater, NumberConstant(4)), Not(Like(v("l"), "%ol%"))),
        Comparison(NumberConstant(1), Comparison.LessOrEqual, v("v")))), Seq(v("l"))),
      build("SELECT ?l WHERE { ?p ex:label ?l ; ex:value ?v . FILTER(?v > 4 && !regex(?l, \"%ol%\") || 1 <= ?v) }"))

  @Test def filtersGroups(): Unit = {
    val count = AggregateColumn(v("c"), "count", v("p"))
    val sum = AggregateColumn(v(".1"), "sum", v("v"))
    assertEquals(
      Project(Filter(
        Aggregate(Values, Seq(v("l")), Seq(count, sum)),
        And(Comparison(v("c"), Comparison.Greater, NumberConstant(1)), Comparison(v(".1"), Comparison.Less, NumberConstant(9)))),
        Seq(v("l"), v("c"))),
      build("SELECT ?l (COUNT(?p) AS ?c) WHERE { ?p ex:label ?l ; ex:value ?v } GROUP BY ?l HAVING (COUNT(?p) > 1 && SUM(?v) < 9)"))
  }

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
        Filter(scan(Product, "p" -> "id", "m" -> "producer", "p.1" -> "altProducer"), Comparison(v("p.1"), Comparison.Equal, v("m"))),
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

  @Test def givesNumbersTheirType(): Unit = {
    val producer = s"<${Namespace}producer>"
    val typed = Product.copy(types = Map(producer -> NumberType.Integer, s"<${Namespace}value>" -> NumberType.Decimal))
    val mapped = typed.copy(functions = Seq(MappedFunction(Some(producer), "scl(+2)")))

    def columnsOf(query: String, source: DataSource): Seq[Seq[org.squerall.Transformation]] = build(query, Seq(source, Producer)) match {
      case Project(Scan(_, columns), _) => columns.map(_.transformations)
      case Project(Join(Scan(_, columns), _), _) => columns.map(_.transformations)
      case plan => throw new AssertionError(plan)
    }

    val toInteger = ToNumber(NumberType.Integer)
    assertEquals(Seq(Nil, Nil, Seq(ToNumber(NumberType.Decimal))), columnsOf("SELECT ?l ?v WHERE { ?p ex:label ?l ; ex:value ?v }", typed))
    assertEquals(Seq(Nil, Seq(toInteger, Scale('+', 1))), columnsOf(s"$Joined TRANSFORM(?p?m.l.scl(+1)) }", typed))
    assertEquals(Seq(Nil, Seq(Scale('+', 2), toInteger)), columnsOf(s"$Joined }", mapped))
    // Functions only transform joins, and the type is that of their results
    assertEquals(Seq(Nil, Nil), columnsOf("SELECT ?m WHERE { ?p ex:producer ?m }", mapped))
  }

  /** Whose IRIs are those of the given table, as the ones of its producers if there are any */
  private def withIris(source: DataSource, table: String): DataSource = source.copy(
    idTemplate = Some(IriTemplate(s"http://ex.org/$table/", "")),
    templates = source.attributes.collect { case (iri, "producer") => iri -> IriTemplate("http://ex.org/Producer/", "") }.toMap)

  @Test def comparesOnlyTheIdsOfIris(): Unit = {
    val sources = Seq(withIris(Product, "Product"), withIris(Producer, "Producer"), withIris(source("person", Seq("name")), "Person"))
    val producer = IriId(IriTemplate("http://ex.org/Producer/", ""))
    val product = IriId(IriTemplate("http://ex.org/Product/", ""))
    val products = Scan(sources.head, Seq(Column(v("p"), "id", Nil, product), Column(v("m"), "producer", Nil, producer)))

    // People are not read
    assertEquals(
      Project(Join(products, Scan(sources(1), Seq(Column(v("m"), "id", Nil, producer), Column(v("n"), "name")))), Seq(v("n"))),
      build(s"$Joined }", sources))
    assertEquals(
      Project(Filter(products, Comparison(AsText(v("m")), Comparison.Equal, TextConstant("101"))), Seq(v("p"))),
      build("SELECT ?p WHERE { ?p ex:producer ?m . FILTER(?m = <http://ex.org/Producer/101>) }", sources))
    assertEquals(
      Project(Filter(products, BooleanConstant(true)), Seq(v("p"))),
      build("SELECT ?p WHERE { ?p ex:producer ?m . FILTER(?p != ?m) }", sources))
  }

  @Test def readsWholeIrisWhenIdsAreAmbiguous(): Unit = {
    val sources = Seq(withIris(Producer, "Producer"), withIris(source("person", Seq("name")), "Person"))
    assertEquals(
      Project(Union(sources.map(source => Scan(source, Seq(
        Column(v("m"), "id", Seq(Prefix(source.idTemplate.get.prefix)), WholeIri(sources.flatMap(_.idTemplate).toSet)), Column(v("n"), "name"))))), Seq(v("m"))),
      build("SELECT ?m WHERE { ?m ex:name ?n }", sources))
  }

  private def assertRejected(query: String, reason: String): Unit = assertRejectedBy(Seq(Product, Producer), query, reason)

  private def assertRejectedBy(sources: Seq[DataSource], query: String, reason: String): Unit =
    try {
      build(query, sources)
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
    val severalAttributes = Producer.copy(idTemplate = Some(IriTemplate("http://ex.org/{}/", "")))
    assertRejectedBy(Seq(severalAttributes), "SELECT ?n WHERE { ?m ex:name ?n . FILTER(?m = <http://ex.org/DE/1>) }", "several attributes")
    assertRejectedBy(Seq(withIris(Product, "Product")), "SELECT ?p WHERE { ?p ex:producer 101 }", "Use <http://ex.org/Producer/101> instead")
    assertRejected(s"$Joined TRANSFORM(?m?p.l.toInt) }", "the query has none")
    assertRejected(s"$Joined TRANSFORM(?p?m.l.toInt && ?p?m.l.scl(+1)) }", "Several transformations")
    assertRejected("SELECT ?n WHERE { ?p ex:producer ?m ; ex:altProducer ?m . ?m ex:name ?n TRANSFORM(?p?m.l.toInt) }", "several predicates")
  }

  @Test def rejectsComparingNumbersWithText(): Unit = {
    val typed = Seq(Product.copy(types = Map(s"<${Namespace}value>" -> NumberType.Integer)))
    Seq("SELECT ?l WHERE { ?p ex:label ?l ; ex:value \"10\" }",
      "SELECT ?l WHERE { ?p ex:label ?l ; ex:value ?v . FILTER(?v < \"9\") }",
      "SELECT ?l WHERE { ?p ex:label ?l ; ex:value ?v . FILTER(true = ?v) }",
      "SELECT ?l (COUNT(?v) AS ?c) WHERE { ?p ex:label ?l ; ex:value ?v } GROUP BY ?l HAVING (?c > \"9\")",
      "SELECT ?l (MAX(?v) AS ?c) WHERE { ?p ex:label ?l ; ex:value ?v } GROUP BY ?l HAVING (?c > \"9\")")
      .foreach(assertRejectedBy(typed, _, "are numbers"))
    build("SELECT ?l WHERE { ?p ex:label ?l ; ex:value \"10\" }") // Not declared as a number
  }

  @Test def rejectsComparingIdsMadeOfSeveralAttributes(): Unit = {
    val template = IriTemplate("http://ex.org/{}/", "")
    val sources = Seq(Product.copy(idTemplate = Some(IriTemplate("http://ex.org/Product/", "")), templates = Map(s"<${Namespace}producer>" -> template,
      s"<${Namespace}altProducer>" -> template)), Producer.copy(idTemplate = Some(template)))
    Seq("SELECT ?n WHERE { ?p ex:producer ?m . ?m ex:name ?n }",
      "SELECT ?m WHERE { ?p ex:producer ?m ; ex:altProducer ?m . ?m ex:name ?n }",
      "SELECT ?m WHERE { ?p ex:producer ?m ; ex:altProducer ?a . FILTER(?m = ?a) }",
      "SELECT DISTINCT ?m WHERE { ?p ex:producer ?m }",
      "SELECT ?m (COUNT(?p) AS ?c) WHERE { ?p ex:producer ?m } GROUP BY ?m")
      .foreach(assertRejectedBy(sources, _, "several attributes"))
    // Mapped as a plain value on one side
    assertRejectedBy(Seq(Product, sources.last), "SELECT ?n WHERE { ?p ex:producer ?m . ?m ex:name ?n }", "several attributes")
    build("SELECT ?m ?n WHERE { ?m ex:name ?n } ORDER BY ?n", sources)
  }

  @Test def translatesTheEvaluationQueries(): Unit = {
    val mapper = new Mapper("evaluation/input_files/mappings.ttl", "evaluation/input_files/config")
    val queries = new File("evaluation/input_files/queries").listFiles
    assertEquals(9, queries.length)
    queries.foreach(file => {
      val (sparql, transformations) = JoinTransformation.extract(Files.read(file.getPath, "query"))
      val plan = new PlanBuilder(mapper.findSources).build(sparql, transformations)
      assertEquals(file.getName, QueryFactory.create(sparql).getResultVars.toArray.toSeq, plan.variables.map(_.name))
    })
  }
}
