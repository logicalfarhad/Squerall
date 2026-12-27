package org.sqltonosql

import com.fasterxml.jackson.databind.ObjectMapper
import org.sqltonosql.loaders.Loader

import java.io.File
import scala.collection.JavaConverters._

/**
 * Loads a BSBM SQL dump into the data source that the config file of Squerall declares for its entity.
 *
 * Arguments: SQL dump, entity (Offer, Product, Review or Person), config file. See evaluation/ folder for an example
 */
object Main {

  def main(args: Array[String]): Unit = args match {
    case Array(sqlDump, entity, configFile) => load(sqlDump, entity, configFile)
    case _ =>
      System.err.println("Usage: Main <SQL dump> <Offer|Product|Review|Person> <config file>")
      sys.exit(1)
  }

  private def load(sqlDump: String, entity: String, configFile: String): Unit = {
    val sources = new ObjectMapper().readTree(new File(configFile)).path("sources").elements.asScala
      .filter(_.path("entity").asText == entity).toList

    /** @param path names of the nested fields, e.g. options and url */
    def setting(path: String*): String =
      sources.map(source => path.foldLeft(source)((node, name) => node.path(name))) match {
        case List(value) if !value.isMissingNode => value.asText
        case _ => throw new IllegalArgumentException(
          s"Expected exactly one '${path.mkString(".")}' for the entity $entity in $configFile")
      }

    entity match {
      case "Offer" =>
        Loader.offer(sqlDump, setting("options", "url"), setting("options", "database"), setting("options", "collection"))
      case "Product" => Loader.product(sqlDump, setting("options", "keyspace"), setting("options", "table"))
      case "Review" => Loader.review(sqlDump, setting("source"))
      case "Person" => Loader.person(sqlDump, setting("source"))
      case _ => throw new IllegalArgumentException(s"Unknown entity: $entity")
    }
  }
}
