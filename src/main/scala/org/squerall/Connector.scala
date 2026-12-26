package org.squerall

import org.apache.spark.sql.{DataFrame, SparkSession}

import scala.collection.JavaConverters._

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
      s"cassandra.${source.options("keyspace")}.${source.options("table")}"
  }

  private object MongoDb extends Connector {
    override def read(source: DataSource, spark: SparkSession): DataFrame =
      spark.read.format("mongodb")
        .option("connection.uri", uri(source.options))
        .option("database", source.options("database"))
        .option("collection", source.options("collection"))
        .option("partitioner", "com.mongodb.spark.sql.connector.read.partitioner.PaginateBySizePartitioner")
        .load()

    /** E.g. mongodb://172.18.160.16,172.18.160.17/db.offer?replicaSet=mongo-rs */
    private def uri(options: Map[String, String]): String = {
      val parameters = options.get("options").filter(_.nonEmpty).fold("")("?" + _)
      s"mongodb://${options("url")}/${options("database")}.${options("collection")}$parameters"
    }

    override def prestoTable(source: DataSource): String =
      s"mongodb.${source.options("database")}.${source.options("collection")}"
  }

  private object Jdbc extends Connector {
    override def read(source: DataSource, spark: SparkSession): DataFrame =
      spark.read.format("jdbc").options(source.options).load()

    // TODO: currently JDBC is only MySQL, improve this
    override def prestoTable(source: DataSource): String = {
      // Get only the database from the URL, e.g. jdbc:mysql://localhost:3306/db?useUnicode=true
      val database = source.options("url").split("/")(3).split("\\?")(0)
      s"mysql.$database.${source.options("dbtable")}"
    }
  }

  private object Elasticsearch extends Connector {
    override def read(source: DataSource, spark: SparkSession): DataFrame =
      spark.read.format("org.elasticsearch.spark.sql").options(source.options).load()
  }

  private object Rdf extends Connector {
    override def read(source: DataSource, spark: SparkSession): DataFrame =
      new NTtoDF().options(source.options.asJava).read(source.path, spark.sparkContext.master).toDF()
  }
}
