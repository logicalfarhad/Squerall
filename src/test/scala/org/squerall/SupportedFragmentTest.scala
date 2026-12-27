package org.squerall

import org.junit.Assert._
import org.junit.Test
import org.squerall.plan.{Plan, PlanBuilder}

class SupportedFragmentTest {

  /** Whatever the query asks for has a source */
  private def plan(query: String): Plan = {
    val (sparql, transformations) = JoinTransformation.extract("PREFIX ex: <http://ex.org/v/> " + query)
    new PlanBuilder((_, pairs) =>
      Seq(DataSource("source", "csv", "id", pairs.toSeq.map { case (predicate, _) => predicate -> "attribute" }, Nil, Map.empty, "source",
        idTemplate = Some(IriTemplate("http://ex.org/v/", ""))))
    ).build(sparql, transformations)
  }

  private def assertRejected(query: String, reason: String): Unit =
    try {
      plan(query)
      fail(s"Should have been rejected: $query")
    } catch {
      case e: SquerallException => assertTrue(s"Expected '$reason' in: ${e.getMessage}", e.getMessage.contains(reason))
    }

  private def assertPatternRejected(pattern: String, reason: String): Unit =
    assertRejected(s"SELECT ?l WHERE { ?p ex:label ?l . $pattern }", reason)

  private val Join = "?p ex:label ?l . ?p ex:producer ?m . ?m ex:name ?n ."

  @Test def rejectsConstants(): Unit = {
    assertPatternRejected("?p ex:producer ex:Acme", "Use rr:template")
    assertPatternRejected("?p ex:country \"DE\"@en", "as a constant")
    assertPatternRejected("ex:Bolt ex:value ?v", "no variable connects")
    assertPatternRejected("?p ex:country \"DE\" . \"Bolt\" ex:value ?v", "only variables and IRIs")
  }

  @Test def rejectsOtherTriples(): Unit = {
    assertPatternRejected("?p ?any ?v", "variable predicate")
    assertPatternRejected("?p a ?class", "rdf:type")
    assertPatternRejected("?p ex:producer [ ex:name ?n ]", "blank nodes")
    assertPatternRejected("?p ex:producer/ex:name ?n", "property path")
    assertPatternRejected("?p ex:similar ?p", "both the subject and the object")
    assertPatternRejected("?p ex:label ?other", "several objects")
    assertPatternRejected("?p ex:altLabel ?l", "joining objects")
    assertPatternRejected("?p ex:producer ?m . ?m ex:name ?l", "joining objects")
  }

  @Test def rejectsOtherPatterns(): Unit = {
    assertPatternRejected("OPTIONAL { ?p ex:value ?v }", "OPTIONAL")
    assertPatternRejected("{ ?p ex:value ?v } UNION { ?p ex:price ?v }", "UNION")
    assertPatternRejected("MINUS { ?p ex:value ?v }", "MINUS")
    assertPatternRejected("BIND(1 AS ?v)", "BIND")
    assertPatternRejected("VALUES ?l { \"Bolt\" }", "VALUES")
    assertPatternRejected("{ SELECT ?p WHERE { ?p ex:value ?v } }", "sub-queries")
    assertPatternRejected("GRAPH ex:g { ?p ex:value ?v }", "GRAPH")
    assertPatternRejected("?x ex:rating ?r", "no variable connects")
  }

  @Test def rejectsFilters(): Unit = {
    val value = "?p ex:value ?v ."
    Seq("?v + 1 > 4", "?v > 1 && ?v + 1 > 4", "?v", "true", "bound(?v)", "?v IN (1, 2)",
      "EXISTS { ?p ex:price ?x }", "str(?v) = \"1\"").foreach(filter =>
      assertPatternRejected(s"$value FILTER($filter)", "FILTER"))
    Seq("\"2008-01-01\"^^<http://www.w3.org/2001/XMLSchema#date>", "\"a\"@en").foreach(constant =>
      assertPatternRejected(s"$value FILTER(?v = $constant)", "as a constant"))
    assertPatternRejected(s"$value FILTER(?v = ex:Acme)", "do not have an rr:template")
    assertPatternRejected("FILTER(?p = 1)", "Use <http://ex.org/v/1> instead")
    assertPatternRejected("FILTER(?p < ex:Bolt)", "only with = and !=")
    assertPatternRejected("FILTER(ex:Bolt = ex:Bolt)", "two constants")
    assertPatternRejected("FILTER regex(?p, \"%Bolt%\")", "whose values are IRIs")
    assertPatternRejected("FILTER(?absent = 1)", "FILTER on ?absent")
    assertPatternRejected("FILTER(?l = \"a\" || ?p = 1)", "make IRIs of it")
  }

  @Test def rejectsRegularExpressions(): Unit = {
    Seq("Bo", "^Bo%", "Bo.*%", "[ab]%").foreach(pattern =>
      assertPatternRejected("FILTER regex(?l, \"" + pattern + "\")", "regular expression"))
    assertPatternRejected("FILTER regex(?l, \"%(bo%\")", "Invalid query")
    assertPatternRejected("FILTER regex(?l, \"%bo%\", \"i\")", "regex only takes")
  }

  @Test def rejectsInvalidSyntax(): Unit = assertRejected("SELECT ?l WHERE { ?p ex:label }", "Invalid query")

  @Test def rejectsModifiers(): Unit = {
    assertRejected("ASK { ?p ex:label ?l }", "only SELECT")
    assertRejected("SELECT ?l FROM ex:g WHERE { ?p ex:label ?l }", "FROM")
    assertRejected("SELECT ?l WHERE { ?p ex:label ?l } OFFSET 2", "OFFSET")
    assertRejected("SELECT ?l WHERE { ?p ex:label ?l } VALUES ?l { \"Bolt\" }", "VALUES")
    assertRejected("SELECT ?l ?absent WHERE { ?p ex:label ?l }", "selecting ?absent")
    assertRejected("SELECT (?v + 1 AS ?w) WHERE { ?p ex:value ?v }", "expression")
    assertRejected("SELECT ?l WHERE { ?p ex:label ?l } ORDER BY strlen(?l)", "only variables")
  }

  @Test def rejectsAggregations(): Unit = {
    def grouped(aggregation: String, modifiers: String = "") =
      s"SELECT ?n ($aggregation AS ?a) WHERE { $Join } GROUP BY ?n $modifiers"

    Seq("COUNT(*)", "COUNT(DISTINCT ?l)", "SAMPLE(?l)", "GROUP_CONCAT(?l)", "SUM(?l + 1)")
      .foreach(aggregation => assertRejected(grouped(aggregation), "aggregation"))
    assertRejected(grouped("SUM(?l) / 2"), "expression")
    assertRejected(grouped("COUNT(?l)", "HAVING (?l > 1)"), "HAVING on ?l")
    assertRejected(grouped("COUNT(?l)", "HAVING (COUNT(DISTINCT ?l) > 1)"), "aggregation")
    assertRejected("SELECT (COUNT(?l) AS ?c) WHERE { ?p ex:label ?l }", "without GROUP BY")
    assertRejected(s"SELECT ?n WHERE { $Join } GROUP BY ?n", "without aggregation")
    assertRejected(s"SELECT ?m (COUNT(?l) AS ?c) WHERE { $Join } GROUP BY ?m", "GROUP BY ?m")
    assertRejected("SELECT (COUNT(?l) AS ?c) WHERE { ?p ex:label ?l } GROUP BY (strlen(?l) AS ?s)", "GROUP BY an expression")
    assertRejected("SELECT ?l (COUNT(?absent) AS ?c) WHERE { ?p ex:label ?l } GROUP BY ?l", "aggregating ?absent")
    assertRejected("SELECT (COUNT(?l) AS ?c) WHERE { ?p ex:label ?l } GROUP BY ?absent", "GROUP BY ?absent")
  }

  @Test def rejectsTransformationsWithoutEffect(): Unit = {
    def transformed(transformation: String, pattern: String = Join) =
      s"SELECT ?l WHERE { $pattern TRANSFORM($transformation) }"

    plan(transformed("?p?m.l.toInt.scl(+1) && ?p?m.r.toInt"))
    assertRejected(transformed("?m?p.l.toInt"), "the query has none")
    assertRejected(transformed("?p?m.x.toInt"), "Malformed")
    assertRejected(transformed("?p?m.l.toInt && ?p?m.l.scl(+1)"), "Several transformations")
    assertRejected(transformed("?p?m.l.toInt", Join + " ?p ex:altProducer ?m ."), "several predicates")
    assertRejected(transformed("?p?m.l.scl(1)"), "needs an operator")
  }

  @Test def rejectsSortingByVariablesThatAreGone(): Unit = {
    assertRejected("SELECT DISTINCT ?l WHERE { ?p ex:label ?l ; ex:value ?v } ORDER BY ?v", "sorted by ?v")
    assertRejected("SELECT (COUNT(?l) AS ?c) WHERE { ?p ex:label ?l ; ex:value ?v ; ex:country ?n } GROUP BY ?n ORDER BY ?v", "not in GROUP BY")
    assertRejected("SELECT ?l WHERE { ?p ex:label ?l } ORDER BY ?absent", "ORDER BY ?absent")
    assertRejected("SELECT DISTINCT ?l (COUNT(?v) AS ?c) WHERE { ?p ex:label ?l ; ex:value ?v } GROUP BY ?l ORDER BY MAX(?v)", "aggregation which is not selected")
    plan("SELECT DISTINCT ?l (COUNT(?v) AS ?c) WHERE { ?p ex:label ?l ; ex:value ?v } GROUP BY ?l ORDER BY COUNT(?v)")
    plan("SELECT DISTINCT ?l (COUNT(?v) AS ?c) WHERE { ?p ex:label ?l ; ex:value ?v } GROUP BY ?l ORDER BY ?c")
    plan("SELECT DISTINCT * WHERE { ?p ex:label ?l ; ex:value ?v } ORDER BY ?v")
  }
}
