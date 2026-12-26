package org.squerall.plan

import org.junit.Assert._
import org.junit.Test
import org.squerall.DataSource

class SqlWriterTest {

  private def v(name: String): Variable = Variable(name)

  private def scan(name: String, columns: (String, String)*): Scan =
    Scan(DataSource(name, "csv", "id", Nil, Nil, Map.empty, name),
      columns.map { case (variable, attribute) => Column(v(variable), attribute) })

  private val Labels = scan("product", "p" -> "id", "l" -> "label")
  private val ByLabel = Seq(SortKey(v("l"), ascending = true))

  private def assertSql(expected: String, plan: Plan): Unit =
    assertEquals(expected.stripMargin, new SqlWriter(SparkDialect, _.path).write(plan))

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
}
