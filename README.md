# Squerall
An implementation of the so-called Semantic Data Lake, using Apache Spark and Presto. Semantic Data Lake is a Data Lake accessed using Semantic Web technologies: ontologies and query language (SPARQL).

Currently supported data sources:
- CSV
- Parquet
- MongoDB
- Cassandra
- JDBC (MySQL)
- RDF files in N-Triples, on Spark only

To get an understanding of Squerall basics, which also helps understand the installation steps hereafter, we need to understand the concepts below:

### 1. Mapping Language and Data Lake Schema
A virtual schema is added to the Data Lake by _mapping_ data elements, e.g., tables and attributes to ontology concepts, e.g., classes and predicates. We benefit from [RML](http://rml.io/) mappings to express those schema mapping links.

An example of such mappings is given below. It maps a collection named _Offer_ (`rml:source "//Offer"`) in a MongoDB database to an ontology class _Offer_ (`rr:class schema:Offer`), meaning that every document in the collection is of type `schema:Offer`. The mappings also link the collection fields `validTo`, `publisher` and `producer` to ontology predicates `bsbm:validTo`, `dc:publisher` and `bsbm:producer`, respectively. The `_id` field found in `rr:subjectMap rr:template "http://example.com/Offer/{_id}"` triple points to the primary key of the MongoDB collection.

```turtle
<#OfferMapping>
	rml:logicalSource [
		rml:source "//Offer";
		nosql:store nosql:mongodb
	];
	rr:subjectMap [
		rr:template "http://example.com/Offer/{_id}";
		rr:class schema:Offer
	];

	rr:predicateObjectMap [
		rr:predicate bsbm:validTo;
		rr:objectMap [rml:reference "validTo"]
	];

	rr:predicateObjectMap [
		rr:predicate dc:publisher;
		rr:objectMap [rml:reference "publisher"]
	];

	rr:predicateObjectMap [
		rr:predicate bsbm:producer;
		rr:objectMap [rr:template "http://example.com/Producer/{producer}"]
	] .
```

Attributes that refer to other entities, like `producer`, use `rr:template` with the same template as the `rr:subjectMap` of these entities, whatever the name of the attribute. Give each class its own template, so that product 10 is not taken for producer 10. With `rml:reference` instead, joins only compare the IDs, and a warning is logged.

Note the presence of the triple `nosql:store nosql:mongodb`, it contains an addition to RML mappings from the [NoSQL ontology](http://purl.org/db/nosql#) to allow stating what type of source it is being mapped.

Attributes holding numbers can declare it with `rr:datatype`, e.g. `rr:objectMap [rml:reference "price"; rr:datatype xsd:decimal]`. This is needed for CSV files, whose values are otherwise text: 10 is sorted before 5. Squerall reads `xsd:integer` and the types derived from it as 64-bit integers, `xsd:decimal` with up to 10 decimal places, and `xsd:double` and `xsd:float` as doubles. Other datatypes are ignored, leaving the values with the type that they have in the source.

See [mappings.ttl](evaluation/input_files/mappings.ttl) for a complete mappings file.

### 2. Data Connection Configurations
In order for data to connect to a data source, users need to provide a set of config parameters, in JSON format. This differs from data source to another, for example for a MongoDB collection, the config parameters could be: database host URL, database name, collection name, and replica set name.

```JSON
{
  "type": "mongodb",
  "options": {
    "url": "127.0.0.1",
    "database": "bsbm",
    "collection": "offer",
    "options": "replicaSet=mongo-rs"
  },
  "source": "//Offer",
  "entity": "Offer"
}
```

The options depend on the type of source:

| Type | Options |
|---|---|
| CSV, Parquet | Those of the Spark reader, e.g. `header` and `delimiter` |
| MongoDB | `url`, `database`, `collection` and, optionally, `options` |
| Cassandra | `keyspace` and `table` |
| JDBC | `url`, including the database, `dbtable`, `user`, `password` and `driver` |
| RDF | `class`: which entities to read, e.g. `http://xmlns.com/foaf/0.1/Person`. The mappings refer to the IRIs of the predicates without `http://`, e.g. `rml:reference "xmlns.com/foaf/0.1/name"`, and to the subjects as `id` |

It is necessary to link the configured source (`"source": "//Offer"`)  to the mapped source (`rml:logicalSource rml:source "//Offer"`, see Mapping section above)

These objects are listed under `sources`, see [config](evaluation/input_files/config) for a complete config file.

### 3. SPARQL Query Interface
SPARQL queries are expressed using the Ontology terms the data was previously mapped to. SPARQL query should conform to the currently supported SPARQL fragment:

```
Query       := Prefix* SELECT Distinguish WHERE { Clauses } Modifiers?
Prefix      := PREFIX "string:" IRI
Distinguish := DISTINCT? ("*" | (Var | Aggregate)+)
Aggregate   := (AggOpe(Var) AS Var)
AggOpe      := SUM | MIN | MAX | AVG | COUNT
Clauses     := TP* Filter*
Filter      := FILTER (Condition)
Condition   := Operand FiltOpe Operand
             | regex(Var, "%string%")
             | Condition && Condition | Condition || Condition | !(Condition)
Operand     := Var | IRI | Literal
FiltOpe     := = | != | < | <= | > | >=
TP          := (Var | IRI) IRI (Var | IRI | Literal) . | Var rdf:type IRI .
Var         := "?string"
Modifiers   := (GROUP BY Var+ (HAVING (Condition))?)? (ORDER BY (ASC|DESC)? Var ...)? (LIMIT k)?
```

IRIs can only be compared with `=` and `!=`, and with other IRIs: `FILTER (?product = <http://example.com/Product/9>)`. This needs an `rr:template` in the mappings. Literals are numbers, booleans and strings. In `HAVING`, operands can also be aggregates, e.g. `HAVING (COUNT(?offer) > 5)`.

In `regex`, `%` matches any sequence of characters and `_` any single one, as in SQL `LIKE`.

The result columns are named after the variables of the query, so `?p` returns `p`. If two variables only differ in case, one of them gets a number, e.g. `N` and `n_2`.

Anything else is rejected with an error saying what is not supported, before any data is read. In particular:
* `OPTIONAL`, `UNION`, `MINUS`, `BIND`, `VALUES`, `OFFSET`, property paths and sub-queries.
* Filters computing values, e.g. `FILTER (?price * 2 > 10)`.
* Object-to-object joins, and a predicate used twice with the same subject.
* Grouping by a _subject_ variable.
* Sorting by a variable that is missing from `SELECT DISTINCT`, or from `GROUP BY` if there is one.
* Mappings whose `rr:template` ends with several attributes, e.g. `http://example.com/{country}-{nr}`.
* Predicates mapped several times in the same mapping.
* Comparing a number with a text, e.g. `FILTER (?price > "5")`, if the mappings declare its `rr:datatype`.
* Joining, comparing or grouping by IRIs whose `rr:template` has several attributes, e.g. `http://example.com/{country}/{nr}`, and `DISTINCT` on them. Only the last attribute is read, so number 1 of one country would match number 1 of another.
* `TRANSFORM` on a join that the query does not have.

Only rows having a value for every predicate of the query are returned.

Some results still differ from standard SPARQL:
* References mapped with `rml:reference` are plain values, so joins only compare IDs. A filter on them takes an ID: `FILTER (?product = 9)`.
* IRIs are returned as their ID, e.g. `9`, and sorted by it. They are only returned whole if the same variable has IRIs of several templates.
* Values that do not fit the `rr:datatype` in the mappings, e.g. `large` as an `xsd:integer`, count as missing.
* Numbers in CSV files are sorted and compared with each other as text if the mappings do not declare their `rr:datatype`. Comparing them with a number, e.g. `FILTER (?price > 5)`, works without it.

### 4. Data Transformations for joins
Data from different data sources may not be readily joinable. Squerall allows the users to declare transformations that are executed on the fly on query-time on join keys. Transformations that hold for all queries can be declared at the mapping level, and those that change from one query to another at the query level.

#### 4.1 Mappings level
Combining FNO along RML mappings allows users to declare that certain data values are not directly mapped to an ontology term, but first transformed using FNO function. For example take the last `rr:predicateObjectMap` and change it as follows:
```turtle
	rr:predicateObjectMap [
		rr:predicate bsbm:producer;
		rr:objectMap <#FunctionMap>
	] .
```
Next:
```turtle
<#FunctionMap>
 fnml:functionValue [
   rml:logicalSource "//Offer" ;

   rr:predicateObjectMap [
     rr:predicate fno:executes ;
     rr:objectMap [rr:constant grel:scale] ] ;

   rr:predicateObjectMap [
     rr:predicate grel:valueParam1 ;
     rr:objectMap [rr:reference "producer"]
   ] ;
   
   rr:predicateObjectMap [
     rr:predicate grel:valueParam2 ;
     rr:objectMap [rr:reference "+123"]
   ] ;

] .
```

This adds 123 to the values of the attribute `producer` when a query joins them. Otherwise they are returned and filtered as they are in the source. The first parameter is the attribute, the next ones are the parameters of the function. `rml:logicalSource` has to be the source of the mapping using the function. Available functions are `grel:scale`, `grel:toInt`, `grel:skip`, `grel:substitute`, `grel:replace`, `grel:prefix` and `grel:postfix`, corresponding to the transformations listed below. The `rr:datatype` of a transformed attribute goes in the function map, and is the type after transforming it.

#### 4.2 Query level (experimental)
Users add a clause at the very end of the basic graph pattern (BGP), in this way:
`TRANSFORM(?leftVariable?rightVariable.[l|r].[transformation]+)`, separating several ones with `&&`. For example, `TRANSFORM(?author?book.l.scl(+123))` instructs Squerall to add 123 to all join values of the left star (e.g., author.hasBook). With `.r` instead, i.e. `TRANSFORM(?author?book.r.scl(+123))`, the transformation(s) apply to the ID of the right star. The list of available transformations is as follows:
- `scl(+int)`, `scl(-int)`, `scl(*int)` shift or scale the join values up or down with a certain numerical value. The operator is mandatory. Text, e.g. from CSV files, is read as integers, and anything else in it counts as missing.
- `toInt` cast the join values to integers.
- `skp(val)` skip a value, so no join using it is possible.
- `substit(val1,val2)` substitute the value `val1` with `val2` whenever encountered in the join values.
- `replc(val1,val2)` replace a substring in the join value with another substring.
- `prefix(val)` add a prefix to every join value.
- `postfix(val)` add a postfix to every join value.

## Setup and Execution

Prerequisites:
- JDK 11
- [Maven](https://maven.apache.org/install.html). It downloads the Scala 2.12 compiler by itself

To build Squerall from the source, run:
```
git clone https://github.com/logicalfarhad/Squerall.git
cd Squerall
mvn package
```
This also runs the tests, `mvn test` runs only them. You find *squerall-1.0.0.jar* in the `target` folder. It does not include Spark, which `spark-submit` provides.

### Running
Squerall takes the following arguments, in this order:

| Argument | Description |
|---|---|
| query file | A file containing a SPARQL query, only |
| mappings file | RML mappings linking data to ontology terms (classes and properties), in Turtle format |
| config file | How to access the data sources (e.g. host, user, password), in JSON format |
| master URI | Spark master, or Presto JDBC URL |
| `r` or `n` | Whether to reorder joins. Currently ignored |
| `s` or `p` | Query engine: Spark or Presto |
| output directory | Optional, and rejected with Presto: where to write all the results, in JSON format. It is replaced at every run, so it must be new, empty or hold only previous results. Without it, all the results are fetched into the memory of the driver, which Spark limits to 1 GB by default (`spark.driver.maxResultSize`). In both cases, the first 50 are printed |

#### Spark
Squerall uses Spark 3.5.10, and the cluster must run Spark 3.5 too. Download it from the [Spark website](https://spark.apache.org/downloads.html). Spark runs either in a single node or in a cluster, see the [standalone cluster guide](https://spark.apache.org/docs/3.5.10/spark-standalone.html).

```
/bin/spark-submit --class org.squerall.Main --master [master URI] --executor-memory [memory] squerall-1.0.0.jar [query file] [mappings file] [config file] [master URI] n s [output directory]
```

For example:
```
/bin/spark-submit --class org.squerall.Main --master spark://172.14.160.146:3077 --executor-memory 250G squerall-1.0.0.jar query.sparql mappings.ttl config spark://172.14.160.146:3077 n s /path/to/results
```

#### Presto
```
java -cp squerall-1.0.0.jar org.squerall.Main query.sparql mappings.ttl config jdbc:presto://localhost:8080 n p
```
Presto needs a catalog for each type of source: `hive` (CSV and Parquet), `cassandra`, `mongodb` and `mysql`. See [examples](evaluation/Presto_files/catalog).

The same IDs may be text in one source and numbers in another, e.g. in a CSV file and in MySQL. Squerall asks Presto for the types of the columns and converts them where they differ, so `1` joins `1`, but `01` does not join `1`.

#### Execution time
Squerall executes a query once and prints its `Query execution time`, in milliseconds. For both engines, it goes from accessing the sources to the last result. It leaves out analysing the query and the mappings, looking up the types of the columns in Presto, starting Spark, opening the connection to Presto, and printing the results. If the query fails, no time is printed and the exit code is not 0.

To compare Spark with Presto:
* Run Spark without an output directory, otherwise the time includes writing the results.
* Spark starts cold at every run, whereas the Presto server is already running and warms up from one query to the next.
* Run each query several times, as a single time varies.

#### Hadoop
CSV and Parquet sources without a scheme (e.g. `/root/data/person.csv`) are read by Spark from HDFS at `hdfs://localhost:9000`. Use a full URI in both the mappings and config files to read from elsewhere, e.g. `file:///root/data/person.csv` or `hdfs://namenode:9000/person.csv`.

HDFS is only needed for the former. Download Hadoop from the [Hadoop website](https://hadoop.apache.org/releases.html).

## Code structure
A query goes through these steps, all in [org.squerall](src/main/scala/org/squerall):

| Step | Code |
|---|---|
| Reads the arguments and the query, times and prints the results | `Main`, `QueryRunner` |
| Takes `TRANSFORM` out of the query, and rejects what is not supported | `JoinTransformation`, `SupportedFragment` |
| Finds the sources having the data, from the mappings and config files | `Mapper` |
| Translates the query to a plan, which is the same for both engines | `plan.PlanBuilder`, using `PatternPlanner` for the triples and `ConditionBuilder` for the filters |
| Writes the plan as SQL | `plan.SqlWriter`, with a `Dialect` for each engine |
| Runs the SQL | `SparkEngine` or `PrestoEngine` |
| Says how each engine reads a type of source | `Connector` |

To support another type of source, add it to `Connector`. The type is the name after `nosql:` in the mappings. See the [design of the query plan](docs/query-plan-design.md) for the reasons behind it.

## Evaluation
See [evaluation](evaluation/README.md) for queries, mappings and results over data generated with the Berlin Benchmark (BSBM).

Credits
-------

Squerall was originally created by Mohamed Nadjib Mami.

License
-------

This project is openly shared under the terms of the __Apache License
v2.0__ ([read for more](./LICENSE)).
