package org.squerall

import org.apache.spark.sql.{DataFrame, SparkSession}

/** How each engine reads a type of source */
trait Connector {

  def read(source: DataSource, spark: SparkSession): DataFrame

  /** Name of the table that Presto reads, e.g. mongodb.bsbm.offers */
  def prestoTable(source: DataSource): String =
    throw new SquerallException(s"Presto cannot read '${source.path}', of type '${source.sourceType}'")
}

object Connector {

  private val BySourceType: Map[String, Connector] = Map(
    "csv" -> Csv,
    "parquet" -> Parquet,
    "cassandra" -> Cassandra,
    "mongodb" -> MongoDb,
    "jdbc" -> Jdbc,
    "elasticsearch" -> Elasticsearch,
    "rdf" -> Rdf)

  def of(source: DataSource): Connector = BySourceType.getOrElse(source.sourceType,
    throw new SquerallException(s"Cannot read '${source.path}', of type '${source.sourceType}'"))

  /** Paths without a scheme are looked up in the local HDFS */
  private def fileUri(path: String): String =
    if (path.matches("[A-Za-z][A-Za-z0-9+.-]*:/.*")) path else s"hdfs://localhost:9000$path"

  private object Csv extends Connector {
    override def read(source: DataSource, spark: SparkSession): DataFrame =
      spark.read.options(source.options).csv(fileUri(source.path))

    override def prestoTable(source: DataSource): String = s"hive.default.${source.entity}"
  }

  private object Parquet extends Connector {
    override def read(source: DataSource, spark: SparkSession): DataFrame =
      spark.read.options(source.options).parquet(fileUri(source.path))

    override def prestoTable(source: DataSource): String = s"hive.default.${source.entity}"
  }

  private object Cassandra extends Connector {
    override def read(source: DataSource, spark: SparkSession): DataFrame =
      spark.read.format("org.apache.spark.sql.cassandra").options(source.options).load()

    override def prestoTable(source: DataSource): String =
      s"cassandra.${source.option("keyspace")}.${source.option("table")}"
  }

  private object MongoDb extends Connector {
    override def read(source: DataSource, spark: SparkSession): DataFrame =
      spark.read.format("mongodb")
        .option("connection.uri", uri(source))
        .option("database", source.option("database"))
        .option("collection", source.option("collection"))
        .option("partitioner", "com.mongodb.spark.sql.connector.read.partitioner.PaginateBySizePartitioner")
        .load()

    /** E.g. mongodb://172.18.160.16,172.18.160.17/db.offer?replicaSet=mongo-rs */
    private def uri(source: DataSource): String = {
      val parameters = source.options.get("options").filter(_.nonEmpty).fold("")("?" + _)
      s"mongodb://${source.option("url")}/${source.option("database")}.${source.option("collection")}$parameters"
    }

    override def prestoTable(source: DataSource): String =
      s"mongodb.${source.option("database")}.${source.option("collection")}"
  }

  private object Jdbc extends Connector {

    /** E.g. db in jdbc:mysql://localhost:3306/db?useUnicode=true */
    private val DatabaseInUrl = "^jdbc:\\w+://[^/]+/([^/?]+)".r

    override def read(source: DataSource, spark: SparkSession): DataFrame =
      spark.read.format("jdbc").options(source.options).load()

    // TODO: currently JDBC is only MySQL, improve this
    override def prestoTable(source: DataSource): String = {
      val url = source.option("url")
      val database = DatabaseInUrl.findFirstMatchIn(url).map(_.group(1)).getOrElse(
        throw new SquerallException(s"The url of '${source.path}' has no database, expected e.g. jdbc:mysql://localhost:3306/db"))
      s"mysql.$database.${source.option("dbtable")}"
    }
  }

  private object Elasticsearch extends Connector {
    override def read(source: DataSource, spark: SparkSession): DataFrame =
      spark.read.format("org.elasticsearch.spark.sql").options(source.options).load()
  }

  private object Rdf extends Connector {
    override def read(source: DataSource, spark: SparkSession): DataFrame =
      NTriples.read(source.path, source.option("class"), spark)
  }
}
