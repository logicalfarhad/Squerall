package org.squerall.plan

import org.junit.Assert._
import org.junit.Test
import org.squerall.Transformation._
import org.squerall.{DataSource, NumberType, Transformation}

class SqlWriterTest {

  private def v(name: String): Variable = Variable(name)

  private def scan(name: String, columns: (String, String)*): Scan =
    Scan(DataSource(name, "parquet", "id", Nil, Nil, Map.empty, name),
      columns.map { case (variable, attribute) => Column(v(variable), attribute) })

  private val Labels = scan("product", "p" -> "id", "l" -> "label")
  private val ByLabel = Seq(SortKey(v("l"), ascending = true))

  private def assertSql(expected: String, plan: Plan, dialect: Dialect = SparkDialect): Unit =
    assertEquals(expected.stripMargin, new SqlWriter(dialect, _.path).write(plan))

  @Test def writesASingleSelectWhenPossible(): Unit =
    assertSql(
      """SELECT t.`id` AS `p`
        |FROM product AS t
        |WHERE t.`id` IS NOT NULL AND t.`label` IS NOT NULL AND t.`label` != 'it\'s \\' AND t.`label` LIKE '%o%'
        |ORDER BY t.`label` ASC
        |LIMIT 3""",
      Limit(Project(Sort(
        Filter(Filter(Labels, Comparison(v("l"), Comparison.NotEqual, TextConstant("it's \\"))), Like(v("l"), "%o%")),
        ByLabel), Seq(v("p"))), 3))

  @Test def sortsBySelectedColumnsAfterRemovingDuplicates(): Unit =
    assertSql(
      """SELECT DISTINCT t.`label` AS `l`
        |FROM product AS t
        |WHERE t.`id` IS NOT NULL AND t.`label` IS NOT NULL
        |ORDER BY `l` ASC""",
      Sort(Distinct(Project(Labels, Seq(v("l")))), ByLabel))

  @Test def joinsOnEverySharedVariable(): Unit =
    assertSql(
      """SELECT l.`p` AS `p`, l.`l` AS `l`, r.`v` AS `v`
        |FROM (SELECT t.`id` AS `p`, t.`label` AS `l`
        |FROM product AS t
        |WHERE t.`id` IS NOT NULL AND t.`label` IS NOT NULL) AS l
        |JOIN (SELECT t.`product` AS `p`, t.`name` AS `l`, t.`value` AS `v`
        |FROM offer AS t
        |WHERE t.`product` IS NOT NULL AND t.`name` IS NOT NULL AND t.`value` IS NOT NULL) AS r
        |ON l.`p` = r.`p` AND l.`l` = r.`l`""",
      Join(Labels, scan("offer", "p" -> "product", "l" -> "name", "v" -> "value")))

  @Test def nestsWhatHasToBeComputedFirst(): Unit =
    assertSql(
      """SELECT t.`l` AS `l`
        |FROM (SELECT t.`id` AS `p`, t.`label` AS `l`
        |FROM product AS t
        |WHERE t.`id` IS NOT NULL AND t.`label` IS NOT NULL
        |LIMIT 3) AS t
        |WHERE t.`l` = 'a'""",
      Project(Filter(Limit(Labels, 3), Comparison(v("l"), Comparison.Equal, TextConstant("a"))), Seq(v("l"))))

  @Test def givesDifferentNamesToVariablesThatOnlyDifferInCase(): Unit =
    assertSql(
      """SELECT t.`id` AS `n`, t.`label` AS `N_2`
        |FROM product AS t
        |WHERE t.`id` IS NOT NULL AND t.`label` IS NOT NULL""",
      scan("product", "n" -> "id", "N" -> "label"))

  @Test def combinesConditions(): Unit =
    assertSql(
      """SELECT t.`id` AS `p`, t.`label` AS `l`
        |FROM product AS t
        |WHERE t.`id` IS NOT NULL AND t.`label` IS NOT NULL AND (t.`label` = 'a' OR NOT ((t.`label` = 'b' AND 1 < t.`id`)))""",
      Filter(Labels, Or(
        Comparison(v("l"), Comparison.Equal, TextConstant("a")),
        Not(And(Comparison(v("l"), Comparison.Equal, TextConstant("b")), Comparison(NumberConstant(1), Comparison.Less, v("p")))))))

  @Test def quotesForPresto(): Unit =
    assertSql(
      """SELECT t."id" AS "p", t."label" AS "l"
        |FROM product AS t
        |WHERE t."id" IS NOT NULL AND t."label" IS NOT NULL AND t."label" = 'x'' OR ''1''=''1'""",
      Filter(Labels, Comparison(v("l"), Comparison.Equal, TextConstant("x' OR '1'='1"))), PrestoDialect)

  private def transformed(name: String, transformations: Transformation*): Scan =
    Scan(scan(name).source, Seq(Column(v("p"), "id", transformations)))

  @Test def leavesOutTheEmptyValuesOfCsvFilesInPresto(): Unit = {
    val csv = transformed("product", Prefix("a"))
    val source = csv.source.copy(sourceType = "csv")
    assertSql(
      """SELECT CONCAT('a', CAST(t."id" AS VARCHAR)) AS "p"
        |FROM product AS t
        |WHERE CONCAT('a', CAST(t."id" AS VARCHAR)) IS NOT NULL AND CAST(t."id" AS VARCHAR) != ''""",
      csv.copy(source = source), PrestoDialect)
    assertSql(
      """SELECT CONCAT('a', t.`id`) AS `p`
        |FROM product AS t
        |WHERE CONCAT('a', t.`id`) IS NOT NULL""",
      csv.copy(source = source))
  }

  @Test def castsToTextOnlyWhereNeeded(): Unit = {
    assertSql(
      """SELECT CONCAT('a', REPLACE(CAST((t."id" + 1) AS VARCHAR), '1', '2')) AS "p"
        |FROM product AS t
        |WHERE CONCAT('a', REPLACE(CAST((t."id" + 1) AS VARCHAR), '1', '2')) IS NOT NULL""",
      transformed("product", Scale('+', 1), Replace("1", "2"), Prefix("a")), PrestoDialect)
    assertSql(
      """SELECT CONCAT('a', REPLACE((t.`id` + 1), '1', '2')) AS `p`
        |FROM product AS t
        |WHERE CONCAT('a', REPLACE((t.`id` + 1), '1', '2')) IS NOT NULL""",
      transformed("product", Scale('+', 1), Replace("1", "2"), Prefix("a")))
  }

  @Test def comparesIris(): Unit = {
    def filtered(prefix: String) = Project(Filter(Labels, Comparison(AsText(v("p"), prefix), Comparison.Equal, TextConstant("1"))), Seq(v("l")))

    assertSql(
      """SELECT t."label" AS "l"
        |FROM product AS t
        |WHERE t."id" IS NOT NULL AND t."label" IS NOT NULL AND CAST(t."id" AS VARCHAR) = '1'""", filtered(""), PrestoDialect)
    assertSql(
      """SELECT t."label" AS "l"
        |FROM product AS t
        |WHERE t."id" IS NOT NULL AND t."label" IS NOT NULL AND CONCAT('a/', CAST(t."id" AS VARCHAR), '') = '1'""", filtered("a/"), PrestoDialect)
    assertSql(
      """SELECT t.`label` AS `l`
        |FROM product AS t
        |WHERE t.`id` IS NOT NULL AND t.`label` IS NOT NULL AND t.`id` = '1'""", filtered(""))
  }

  @Test def givesNumbersTheirType(): Unit = {
    assertSql(
      """SELECT TRY_CAST(t.`id` AS DECIMAL(38, 10)) AS `p`
        |FROM product AS t
        |WHERE TRY_CAST(t.`id` AS DECIMAL(38, 10)) IS NOT NULL""",
      transformed("product", ToNumber(NumberType.Decimal)))
    assertSql(
      """SELECT CONCAT('a', CAST(TRY_CAST(t."id" AS BIGINT) AS VARCHAR)) AS "p"
        |FROM product AS t
        |WHERE CONCAT('a', CAST(TRY_CAST(t."id" AS BIGINT) AS VARCHAR)) IS NOT NULL""",
      transformed("product", ToNumber(NumberType.Integer), Prefix("a")), PrestoDialect)
  }

  @Test def joinsAndUnitesTextWithOtherTypes(): Unit = {
    assertSql(
      """SELECT l."p" AS "p"
        |FROM (SELECT NULLIF(CAST(t."id" AS VARCHAR), '1') AS "p"
        |FROM product AS t
        |WHERE NULLIF(CAST(t."id" AS VARCHAR), '1') IS NOT NULL) AS l
        |JOIN (SELECT CAST(t."id" AS INTEGER) AS "p"
        |FROM offer AS t
        |WHERE CAST(t."id" AS INTEGER) IS NOT NULL) AS r
        |ON l."p" = CAST(r."p" AS VARCHAR)""",
      Join(transformed("product", Skip("1")), transformed("offer", ToInt)), PrestoDialect)
    assertSql(
      """SELECT t."p" AS "p"
        |FROM (SELECT CONCAT(CAST(t."id" AS VARCHAR), 'x') AS "p"
        |FROM product AS t
        |WHERE CONCAT(CAST(t."id" AS VARCHAR), 'x') IS NOT NULL
        |UNION ALL
        |SELECT CAST(t."id" AS VARCHAR) AS "p"
        |FROM offer AS t
        |WHERE t."id" IS NOT NULL) AS t""",
      Union(Seq(transformed("product", Postfix("x")), transformed("offer"))), PrestoDialect)
  }

  private def csv(name: String, transformations: Transformation*): Scan = {
    val scan = transformed(name, transformations: _*)
    scan.copy(source = scan.source.copy(sourceType = "csv"))
  }

  @Test def readsTextAsNumbersToCompareIt(): Unit = {
    def where(plan: Plan, dialect: Dialect): String = new SqlWriter(dialect, _.path)
      .write(Filter(plan, Comparison(v("p"), Comparison.Greater, NumberConstant(5)))).split(" AND ").last

    assertEquals("TRY_CAST(t.\"id\" AS DOUBLE) > 5", where(csv("product"), PrestoDialect))
    assertEquals("TRY_CAST(t.`id` AS DOUBLE) > 5", where(csv("product"), SparkDialect))
    assertEquals("TRY_CAST(t.\"id\" AS BIGINT) > 5", where(csv("product", ToNumber(NumberType.Integer)), PrestoDialect))
    assertEquals("t.\"id\" > 5", where(transformed("product"), PrestoDialect)) // The source has the type
  }

  private def onPresto(plan: Plan, types: (String, String)*): String = {
    val kinds = types.toMap.mapValues(ValueKind.ofPrestoType)
    new SqlWriter(PrestoDialect, _.path, new ValueKinds((source, _) => kinds(source.path))).write(plan)
  }

  @Test def joinsTextWithNumbersInPresto(): Unit = {
    def condition(left: String, right: String): String =
      onPresto(Join(csv("product"), transformed("offer")), "product" -> left, "offer" -> right).split("\nON ").last

    assertEquals("""l."p" = CAST(r."p" AS VARCHAR)""", condition("varchar(5)", "integer"))
    assertEquals("""CAST(l."p" AS VARCHAR) = r."p"""", condition("bigint", "varchar"))
    assertEquals("""TRY_CAST(l."p" AS DOUBLE) = r."p"""", condition("varchar", "double"))
    assertEquals("""l."p" = TRY_CAST(r."p" AS DOUBLE)""", condition("decimal(5,2)", "char(3)"))
    // Presto compares these by itself
    Seq("varchar(5)" -> "varchar", "integer" -> "bigint", "integer" -> "double", "date" -> "date").foreach { case (left, right) =>
      assertEquals("""l."p" = r."p"""", condition(left, right))
    }
  }

  @Test def unitesTextWithNumbersInPresto(): Unit =
    assertEquals(
      """SELECT t."p" AS "p"
        |FROM (SELECT t."id" AS "p"
        |FROM product AS t
        |WHERE t."id" IS NOT NULL
        |UNION ALL
        |SELECT CAST(t."id" AS VARCHAR) AS "p"
        |FROM offer AS t
        |WHERE t."id" IS NOT NULL) AS t""".stripMargin,
      onPresto(Union(Seq(transformed("product"), transformed("offer"))), "product" -> "varchar", "offer" -> "bigint"))

  @Test def scalesTextAsIntegers(): Unit =
    assertSql(
      """SELECT CONCAT('x', CAST((TRY_CAST(t."id" AS BIGINT) + 1) AS VARCHAR)) AS "p"
        |FROM product AS t
        |WHERE CONCAT('x', CAST((TRY_CAST(t."id" AS BIGINT) + 1) AS VARCHAR)) IS NOT NULL AND CAST(t."id" AS VARCHAR) != ''""",
      csv("product", Scale('+', 1), Prefix("x")), PrestoDialect)
}
