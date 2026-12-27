# Squerall: one query plan for both engines

*Designed on 26 December 2026. Steps 1 to 7 of the [order of work](#order-of-work) are built and both engines use the plan. `OPTIONAL` and `UNION` are left.*

Squerall translates each SPARQL query into one typed plan, and generates the SQL for both Spark and Presto from that plan. Before, each engine assembled loose pieces of the query in its own way, so features such as `OPTIONAL`, `UNION` and `&&` would have had to be built twice.

> **Alternative:** Ontop also ran all 9 evaluation queries on Presto, with the same values as Squerall in about the same time, and already supports most of SPARQL. See [the evaluation](../evaluation/ontop/README.md) and the [decisions](#decisions).

## The problem

Squerall could reject the queries it did not support, but its structure made it hard to support them.

Before:

```mermaid
flowchart LR
  A[SPARQL] --> B["Loose pieces:<br/>stars, columns, filters as text"]
  B --> C[Spark: its own DataFrame code]
  B --> D[Presto: its own SQL code]
```

Now:

```mermaid
flowchart LR
  A[SPARQL] --> B["Typed query plan:<br/>scan, filter, join, union"]
  B --> C[One SQL writer]
  C --> D[Spark]
  C --> E[Presto]
```

- **There was no place for new features.** A query became a map of stars, a list of joins and a list of filters. None of these could hold an `OPTIONAL` or a `UNION`.
- **Filters were text.** A filter was a column name, an operator and a string, so it could not hold `&&` or compare two variables.
- **Every feature was written twice.** Transformations, for example, existed once as Spark DataFrame code and once as Presto SQL.
- **Column names leaked into the results.** Selecting `?l` returned a column called `p_label_ex`.

## Goals

- Add a SPARQL feature once, for both engines.
- Return what standard SPARQL returns, or fail with a clear error.
- Add a type of source without editing either engine.
- Keep the 9 evaluation queries working at every step.

Out of scope: a SPARQL endpoint, a query optimizer of our own, moving from Presto to Trino, and full SPARQL 1.1. Spark and Presto already push filters down and choose join strategies.

## The query plan

The plan is a tree of a few operators, whose columns are the variables of the query. Conditions are typed expressions instead of text.

```scala
sealed trait Plan
case class Scan(source: DataSource, columns: Seq[Column])       // one star, from one source, transformed
case class Filter(input: Plan, condition: Expr)
case class Join(left: Plan, right: Plan)                        // on the variables that both share
case class LeftJoin(left: Plan, right: Plan, condition: Option[Expr])
case class Union(inputs: Seq[Plan])
case class Aggregate(input: Plan, by: Seq[Variable], functions: Seq[AggregateColumn])
case class Project(input: Plan, variables: Seq[Variable])
case class Distinct(input: Plan)
case class Sort(input: Plan, keys: Seq[SortKey])
case class Limit(input: Plan, size: Long)

sealed trait Expr   // Variable, constants, Comparison, And, Or, Not, IsBound, Like
```

`LeftJoin` and `IsBound` come with `OPTIONAL`. The rest is in [Plan.scala](../src/main/scala/org/squerall/plan/Plan.scala).

### From SPARQL to the plan

Jena already does the hard part. `Algebra.compile`, in the Jena 4.4 that Squerall uses, turns a query into a tree of operators that follows the SPARQL specification. Squerall translates that tree instead of reading the query text.

| SPARQL | Jena operator | Plan |
| --- | --- | --- |
| Triples | `bgp` | A `Scan` per star, with a `Join` between stars |
| Constant object, e.g. `"Bolt"`, or constant IRI | `bgp` | `Filter` on the scanned column |
| `FILTER`, with `&&`, `\|\|` and `!` | `filter` | `Filter` |
| `OPTIONAL` | `leftjoin` | `LeftJoin`, holding the filters inside the `OPTIONAL` |
| `UNION` | `union` | `Union` |
| `GROUP BY`, aggregates | `group`, `extend` | `Aggregate` |
| `HAVING` | `filter` over `group` | `Filter` over `Aggregate` |
| `ORDER BY`, `LIMIT` | `order`, `slice` | `Sort`, `Limit` |

- **Several sources for a star** become a `Union` of scans.
- **`TRANSFORM`** and the functions in the mappings belong to the columns of a `Scan`. A variable then has the same value on both sides of a join, so joins only need to know which variables they share.
- **Unknown operators are rejected**, so anything not translated still fails with a clear error. `SupportedFragment` still checks the query first, as it can name what the user wrote.

[PlanBuilder](../src/main/scala/org/squerall/plan/PlanBuilder.scala) translates the operators. It leaves the triples to `PatternPlanner`, conditions to `ConditionBuilder`, and `IriRules` says how both compare IRIs.

## Matching standard SPARQL

Squerall started with three known differences in the queries it accepts. Each is fixed in the plan, so both engines get the fix. Steps 6 and 7 fixed them, the last one only for mappings that opt in.

The [comparison with Jena](../src/test/scala/org/squerall/JenaComparisonTest.scala) checks them, and found two more in the shape of the results. Steps 3 and 4 fixed both:

- A joined variable was returned once per star having it, so `SELECT ?m` could return two columns.
- Aggregates always came last, whatever their place in `SELECT`.

A column of the plan is a variable, so it can express neither. The columns of the results change, but not their values.

| Difference | Example before | In the plan |
| --- | --- | --- |
| Missing values are returned as nulls | A product without a value still matches `?p ex:value ?v` | `Scan` drops rows where a required column is null. Only `OPTIONAL` produces nulls |
| Numbers in CSV files are text for Spark | `ORDER BY ?v` returns 10 before 5, and `FILTER (?v > 5)` leaves 5.5 out | Numbers take their type from `rr:datatype` in the mappings, otherwise from the source |
| Joins compare plain values, not IRIs | Product 10 can join a producer 10 | Columns know whether they hold an IRI or a plain value |

### IRIs need a gradual change

Strict IRIs would have broken every join of the evaluation queries. All five templates in [their mappings](../evaluation/input_files/mappings.ttl) were `http://example.com/{…}`, so product 10 and producer 10 had the same IRI. References to other entities were mapped as plain values, which never equal an IRI in SPARQL.

Strict rules only apply where the mappings give enough information:

| Join between | Result |
| --- | --- |
| Two IRIs with the same template | Compares the keys only, so filters and joins still reach the source |
| Two IRIs with different templates | No rows, as in SPARQL, with a warning |
| An IRI and a plain value | Compares plain values, with a warning |

Mappings opt in by giving an object its own `rr:template`, e.g. `http://example.com/Producer/{producer}`. The evaluation mappings now have one template per class. The filters of Q7, Q8 and Q10 changed, as they compared `?product` with a number.

- **Sources that cannot match are not read.** Joining `?m` with the producers of products leaves people out, even if they also have the predicates of `?m`.
- **IRIs of several attributes are not compared.** Only the last attribute is read, so queries that need to compare them are rejected.
- **Whole IRIs are only built when needed**, that is, when the IRIs of a variable follow several templates. Results then have whole IRIs too, and IDs otherwise.
- **Comparing an IRI with a number or a text is rejected.** It would never match, so the error gives the IRI to use instead.

### Limits of OPTIONAL

A variable that an `OPTIONAL` may leave unbound cannot be used to join another pattern. SPARQL has special rules for that case that SQL joins do not follow, so such queries stay rejected.

## Engines and sources

Both engines run SQL, so one SQL writer serves both, with a small dialect for each. Spark registers every source as a temporary view and runs the generated SQL. Its own optimizer handles SQL and DataFrames alike, so this should not cost performance.

| Dialect difference | Spark | Presto |
| --- | --- | --- |
| Quoting names | `` `name` `` | `"name"` |
| Text type | `STRING` | `VARCHAR` |
| Reading a source | Temporary view | Table of a catalog |
| Comparing text with numbers | Converts them by itself | Refuses to, so their types are looked up and converted in the SQL |
| Missing values in CSV files | `NULL` | Empty text, as Hive reads them |

Each type of source becomes one class, which says how each engine reads it:

```scala
trait Connector {
  def read(source: DataSource, spark: SparkSession): DataFrame // for Spark
  def prestoTable(source: DataSource): String                  // e.g. mongodb.bsbm.offers
}
```

Not done yet: the values now fixed in the code move to the config file, keeping the current values as defaults: `hdfs://localhost:9000`, the Presto catalog names, and MySQL as the only JDBC database.

Running and timing stay as they are: an untimed `prepare`, then one execution read to the last row.

## Order of work

Each step is one pull request that can be merged on its own. Work can stop after any step and leave a working system.

| # | Pull request | Results change? | Proof |
| --- | --- | --- | --- |
| 1 | **Done.** Tests comparing Squerall with Jena on the same data | No | Differences found are listed as known |
| 2 | **Done.** The plan, and its translation from SPARQL. Not used yet | No | Unit tests on plans |
| 3 | **Done.** SQL writer and connectors. Spark switches to them | Only the columns, see [above](#matching-standard-sparql) | Same values as before on all test and evaluation queries |
| 4 | **Done.** Presto switches, and the old planner is deleted | Only the columns, as in step 3 | Evaluation queries on live Presto |
| 5 | **Done.** Constants, `&&`, `\|\|`, `!`, filters between variables, `HAVING` | New queries | Comparison with Jena |
| 6 | **Done.** Missing values and column types | Yes, corrected | Comparison with Jena |
| 7 | **Done.** IRIs from the templates in the mappings | Only where mappings opt in | Comparison with Jena |
| 8 | `OPTIONAL` | New queries | Comparison with Jena |
| 9 | `UNION` | New queries | Comparison with Jena |

### Comparing with Jena

The tests describe small tables once, write them both as CSV files with mappings and as RDF, then run the same query on Jena and on Squerall. Both must return the same rows, ignoring their order unless the query sorts. This checks correctness against an independent implementation instead of expected results written by hand.

CI runs this on Spark. Presto needs a server, so CI checks its generated SQL, and the evaluation queries run by hand on a live Presto from step 4 on.

## Alternatives

| Alternative | For | Against |
| --- | --- | --- |
| Adopt [Ontop](https://ontop-vkg.org/guide/) | Mature. Supports most of SPARQL 1.1, and lists Spark, Trino and PrestoDB as supported | Runs [all 9 evaluation queries](../evaluation/ontop/README.md) on Presto, but was not tried on Spark. `TRANSFORM` has to be rewritten, e.g. as a `FILTER` |
| Keep adding to the current code | No groundwork | `OPTIONAL` and `UNION` do not fit, and everything is written twice |
| Build on Apache Calcite | Provides a plan, an optimizer and SQL dialects | A large dependency for about ten operators |
| Keep only one engine | Half of the engine code | Loses the comparison between Spark and Presto |

## Risks

- **Spark SQL may differ from the DataFrame code** in details such as casts. Step 3 compares both on every query before the old code goes.
- **Execution times may change.** Rerun the evaluation on both engines after steps 3 and 4. Results from before and after should not be mixed.
- **Presto 304 is old** and may lack some SQL. Each new feature needs a check on it, and moving to Trino may become necessary.

## Decisions

- [x] **Build this, or adopt Ontop?** Build this. The recommendation was to adopt Ontop, as it [ran the 9 evaluation queries](../evaluation/ontop/README.md) with the same results, and to build this only if Squerall's own approach is the research subject, or if Spark is required and Ontop falls short on it.
- [x] **Which names do result columns get?** Those of the query, so `?l` returns `l`. Scripts reading `p_label_ex` need updating.
- [x] **What happens when an IRI is joined with a plain value?** Only IDs are compared, with a warning, as rejecting it would break existing mappings.
- [x] **Do the evaluation mappings move to one IRI template per class?** Yes, along with the filters of Q7, Q8 and Q10.
