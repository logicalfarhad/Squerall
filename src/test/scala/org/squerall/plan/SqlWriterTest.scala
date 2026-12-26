package org.squerall.plan

import org.junit.Assert._
import org.junit.Test
import org.squerall.Transformation._
import org.squerall.{DataSource, Transformation}

class SqlWriterTest {

  private def v(name: String): Variable = Variable(name)

  private def scan(name: String, columns: (String, String)*): Scan =
    Scan(DataSource(name, "csv", "id", Nil, Nil, Map.empty, name),
      columns.map { case (variable, attribute) => Column(v(variable), attribute) })

  private val Labels = scan("product", "p" -> "id", "l" -> "label")
  private val ByLabel = Seq(SortKey(v("l"), ascending = true))

  private def assertSql(expected: String, plan: Plan, dialect: Dialect = SparkDialect): Unit =
    assertEquals(expected.stripMargin, new SqlWriter(dialect, _.path).write(plan))

  @Test def writesASingleSelectWhenPossible(): Unit =
    assertSql(
      """SELECT t.`id` AS `p`
        |FROM product AS t
        |WHERE t.`label` != 'it\'s \\' AND t.`label` LIKE '%o%'
        |ORDER BY t.`label` ASC
        |LIMIT 3""",
      Limit(Project(Sort(
        Filter(Filter(Labels, Comparison(v("l"), Comparison.NotEqual, TextConstant("it's \\"))), Like(v("l"), "%o%")),
        ByLabel), Seq(v("p"))), 3))

  @Test def sortsBySelectedColumnsAfterRemovingDuplicates(): Unit =
    assertSql(
      """SELECT DISTINCT t.`label` AS `l`
        |FROM product AS t
        |ORDER BY `l` ASC""",
      Sort(Distinct(Project(Labels, Seq(v("l")))), ByLabel))

  @Test def joinsOnEverySharedVariable(): Unit =
    assertSql(
      """SELECT l.`p` AS `p`, l.`l` AS `l`, r.`v` AS `v`
        |FROM (SELECT t.`id` AS `p`, t.`label` AS `l`
        |FROM product AS t) AS l
        |JOIN (SELECT t.`product` AS `p`, t.`name` AS `l`, t.`value` AS `v`
        |FROM offer AS t) AS r
        |ON l.`p` = r.`p` AND l.`l` = r.`l`""",
      Join(Labels, scan("offer", "p" -> "product", "l" -> "name", "v" -> "value")))

  @Test def nestsWhatHasToBeComputedFirst(): Unit =
    assertSql(
      """SELECT t.`l` AS `l`
        |FROM (SELECT t.`id` AS `p`, t.`label` AS `l`
        |FROM product AS t
        |LIMIT 3) AS t
        |WHERE t.`l` = 'a'""",
      Project(Filter(Limit(Labels, 3), Comparison(v("l"), Comparison.Equal, TextConstant("a"))), Seq(v("l"))))

  @Test def givesDifferentNamesToVariablesThatOnlyDifferInCase(): Unit =
    assertSql(
      """SELECT t.`id` AS `n`, t.`label` AS `N_2`
        |FROM product AS t""",
      scan("product", "n" -> "id", "N" -> "label"))

  @Test def combinesConditions(): Unit =
    assertSql(
      """SELECT t.`id` AS `p`, t.`label` AS `l`
        |FROM product AS t
        |WHERE (t.`label` = 'a' OR NOT ((t.`label` = 'b' AND 1 < t.`id`)))""",
      Filter(Labels, Or(
        Comparison(v("l"), Comparison.Equal, TextConstant("a")),
        Not(And(Comparison(v("l"), Comparison.Equal, TextConstant("b")), Comparison(NumberConstant(1), Comparison.Less, v("p")))))))

  @Test def quotesForPresto(): Unit =
    assertSql(
      """SELECT t."id" AS "p", t."label" AS "l"
        |FROM product AS t
        |WHERE t."label" = 'x'' OR ''1''=''1'""",
      Filter(Labels, Comparison(v("l"), Comparison.Equal, TextConstant("x' OR '1'='1"))), PrestoDialect)

  private def transformed(name: String, transformations: Transformation*): Scan =
    Scan(scan(name).source, Seq(Column(v("p"), "id", transformations)))

  @Test def castsToTextOnlyWhereNeeded(): Unit = {
    assertSql(
      """SELECT CONCAT('a', REPLACE(CAST((t."id" + 1) AS VARCHAR), '1', '2')) AS "p"
        |FROM product AS t""",
      transformed("product", Scale('+', 1), Replace("1", "2"), Prefix("a")), PrestoDialect)
    assertSql(
      """SELECT CONCAT('a', REPLACE((t.`id` + 1), '1', '2')) AS `p`
        |FROM product AS t""",
      transformed("product", Scale('+', 1), Replace("1", "2"), Prefix("a")))
  }

  @Test def joinsAndUnitesTextWithOtherTypes(): Unit = {
    assertSql(
      """SELECT l."p" AS "p"
        |FROM (SELECT NULLIF(CAST(t."id" AS VARCHAR), '1') AS "p"
        |FROM product AS t) AS l
        |JOIN (SELECT CAST(t."id" AS INTEGER) AS "p"
        |FROM offer AS t) AS r
        |ON l."p" = CAST(r."p" AS VARCHAR)""",
      Join(transformed("product", Skip("1")), transformed("offer", ToInt)), PrestoDialect)
    assertSql(
      """SELECT t."p" AS "p"
        |FROM (SELECT CONCAT(CAST(t."id" AS VARCHAR), 'x') AS "p"
        |FROM product AS t
        |UNION ALL
        |SELECT CAST(t."id" AS VARCHAR) AS "p"
        |FROM offer AS t) AS t""",
      Union(Seq(transformed("product", Postfix("x")), transformed("offer"))), PrestoDialect)
  }
}
