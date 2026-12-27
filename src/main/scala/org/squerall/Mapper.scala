package org.squerall

import org.apache.jena.query.{QueryExecutionFactory, QueryFactory, QuerySolution, QuerySolutionMap}
import org.apache.jena.rdf.model.{Model, Resource}
import org.apache.jena.riot.RDFDataMgr
import org.squerall.Naming._
import play.api.libs.json.{Json, Reads}

import scala.collection.JavaConverters._

/**
 * Finds the data sources relevant to a query, using the RML mappings and the config file.
 *
 * Originally created by mmami on 30.01.17
 */
class Mapper(mappingsFile: String, configFile: String) extends Logging {

  import Mapper._

  private lazy val mappings: Model = RDFDataMgr.loadModel(mappingsFile)

  private lazy val configBySource: Map[String, SourceConfig] =
    (Json.parse(Files.read(configFile)) \ "sources").as[Seq[SourceConfig]].map(config => config.source -> config).toMap

  /** Sources having all the predicates of the star, and its class if there is any */
  def findDataSources(star: String, predicatesObjects: collection.Set[(String, String)]): Seq[DataSource] = {
    logger.info(s"Looking for data sources relevant to $star, having: $predicatesObjects")

    val (types, others) = predicatesObjects.toSeq.partition(_._1 == RdfType)
    val predicates = others.map(_._1).distinct

    val classPatterns = types.map { case (_, cls) => s"?mp rr:subjectMap ?sm . ?sm rr:class $cls ." }
    val predicatePatterns = predicates.zipWithIndex.map { case (predicate, i) =>
      s"?mp rr:predicateObjectMap ?pom$i . ?pom$i rr:predicate $predicate . ?pom$i rr:objectMap ?om$i ."
    }

    select(
      s"""SELECT DISTINCT ?mp ?src ?type WHERE {
         |  ?mp rml:logicalSource ?ls .
         |  ?ls rml:source ?src .
         |  ?ls nosql:store ?type .
         |  ${(classPatterns ++ predicatePatterns).mkString("\n  ")}
         |}""".stripMargin
    ).map(solution => {
      // Several mappings may use the same source, so read the rest from this one only
      val mapping = solution.getResource("mp")
      val path = solution.get("src").toString
      val sourceType = splitIri(solution.get("type").toString)._2
      logger.info(s"Relevant source detected [$path] of type [$sourceType]")

      val config = configBySource.getOrElse(path,
        throw new SquerallException(s"The mappings use the source '$path', which is missing in $configFile"))
      val mapped = predicates.map(predicate => mappingOf(mapping, path, predicate))

      val (idAttribute, idTemplate) = parseTemplate(subjectTemplateOf(mapping, path))

      DataSource(path, sourceType, idAttribute, mapped.map(p => p.predicate -> p.attribute),
        mapped.flatMap(_.function) ++ subjectFunctions(mapping, path), config.options, config.entity,
        mapped.flatMap(p => p.numberType.map(p.predicate -> _)).toMap,
        Some(idTemplate), mapped.flatMap(p => p.template.map(p.predicate -> _)).toMap)
    }).distinct // Mappings reading the same data would duplicate it
  }

  private def mappingOf(mapping: Resource, source: String, predicate: String): MappedPredicate = {
    val solutions = select(
      s"""SELECT ?om ?r ?datatype ?template ?termType WHERE {
         |  ?mp rr:subjectMap ?sm .
         |  ?sm rr:template ?id .
         |  ?mp rr:predicateObjectMap ?pom .
         |  ?pom rr:predicate $predicate .
         |  ?pom rr:objectMap ?om .
         |  OPTIONAL { ?om rml:reference ?r }
         |  OPTIONAL { ?om rr:datatype ?datatype }
         |  OPTIONAL { ?om rr:template ?template }
         |  OPTIONAL { ?om rr:termType ?termType }
         |}""".stripMargin, Some(mapping))

    val solution = solutions.lastOption.getOrElse(
      throw new SquerallException(s"The mappings of '$source' have no rr:template in their rr:subjectMap"))
    val objectMap = solution.getResource("om")
    val numberType = Option(solution.get("datatype")).flatMap(datatype => NumberType.of(datatype.toString))

    if (objectMap.isURIResource) { // the case of FunctionMap
      val function = functionCall(objectMap.getURI, source)
      val attribute = function.fold("")(_.attribute)
      MappedPredicate(predicate, attribute, function.map(f => MappedFunction(Some(predicate), f.transformation)), numberType, None)
    } else if (solution.contains("template")) {
      if (Option(solution.get("termType")).exists(termType => splitIri(termType.toString)._2 != "IRI"))
        throw new SquerallException(s"The rr:template of $predicate in '$source' has another rr:termType than rr:IRI")
      val (attribute, template) = parseTemplate(solution.get("template").toString)
      MappedPredicate(predicate, attribute, None, None, Some(template))
    } else {
      val attribute = Option(solution.get("r")).getOrElse(throw new SquerallException(
        s"Relevant source '$source' detected but $predicate cannot be read due to mappings issues. " +
          "For example, are you using `rr:parentTriplesMap` instead of `rml:reference` or `rr:template`?"))
      MappedPredicate(predicate, attribute.toString, None, numberType, None)
    }
  }

  private def subjectFunctions(mapping: Resource, source: String): Seq[MappedFunction] =
    select(
      """SELECT ?fn WHERE {
        |  ?mp rr:subjectMap ?sm .
        |  ?sm rr:objectMap ?fn .
        |}""".stripMargin, Some(mapping)
    ).flatMap(solution => functionCall(solution.getResource("fn").getURI, source))
      .map(function => MappedFunction(None, function.transformation))

  private def functionCall(functionMap: String, source: String): Option[FunctionCall] = {
    // The number of parameters is unknown, so get one per solution. valueParam1 is the attribute, the following
    // ones are the parameters of the function
    val solutions = select(
      s"""SELECT ?fn ?ref WHERE {
         |  <$functionMap> fnml:functionValue ?fv .
         |  ?fv rml:logicalSource "$source" .
         |  ?fv rr:predicateObjectMap ?pom .
         |  ?pom rr:predicate fno:executes .
         |  ?pom rr:objectMap ?om .
         |  ?om rr:constant ?fn .
         |  ?fv rr:predicateObjectMap ?pom1 .
         |  ?pom1 rr:predicate ?param .
         |  ?pom1 rr:objectMap ?om1 .
         |  ?om1 rr:reference ?ref .
         |} ORDER BY ?param""".stripMargin)

    solutions.map(_.get("ref").toString) match {
      case attribute +: parameters =>
        Some(FunctionCall(attribute, Transformation.fromFunction(solutions.head.get("fn").toString, parameters)))
      case _ => None
    }
  }

  private def subjectTemplateOf(mapping: Resource, source: String): String =
    select(
      """SELECT ?t WHERE {
        |  ?mp rr:subjectMap ?sm .
        |  ?sm rr:template ?t .
        |}""".stripMargin, Some(mapping)
    ).lastOption.map(_.get("t").toString).getOrElse(
      throw new SquerallException(s"The mappings of '$source' have no rr:template in their rr:subjectMap"))

  /** @param mapping what ?mp stands for in the query, any mapping by default */
  private def select(query: String, mapping: Option[Resource] = None): Seq[QuerySolution] = {
    val bindings = new QuerySolutionMap
    mapping.foreach(bindings.add("mp", _))
    val execution = QueryExecutionFactory.create(QueryFactory.create(Prefixes + query), mappings, bindings)
    try execution.execSelect().asScala.toList finally execution.close()
  }
}

object Mapper {

  private case class SourceConfig(source: String, options: Map[String, String], entity: String)

  private implicit val sourceConfigReads: Reads[SourceConfig] = Json.reads[SourceConfig]

  /** Attribute that a predicate is mapped to, with the function transforming it, its type and its template if there are any */
  private case class MappedPredicate(predicate: String,
                                     attribute: String,
                                     function: Option[MappedFunction],
                                     numberType: Option[NumberType],
                                     template: Option[IriTemplate])

  private case class FunctionCall(attribute: String, transformation: String)

  private val Placeholder = "\\{([^{}]+)\\}".r

  /**
   * Splits a template at the attribute in its last part having any, e.g. http://example.com/item-{nr} -> nr. IDs made of several attributes cannot be joined with a single one, so they are rejected
   */
  private[squerall] def parseTemplate(template: String): (String, IriTemplate) =
    template.split("/").reverseIterator.map(Placeholder.findAllMatchIn(_).map(_.group(1)).toList).find(_.nonEmpty) match {
      case Some(List(attribute)) =>
        val id = Placeholder.findAllMatchIn(template).toList.last
        (attribute, IriTemplate(Placeholder.replaceAllIn(template.substring(0, id.start), "{}"), template.substring(id.end)))
      case _ => throw new SquerallException(
        s"The rr:template '$template' needs exactly one attribute as ID, e.g. http://example.com/{id}")
    }

  private val Prefixes =
    """PREFIX rml: <http://semweb.mmlab.be/ns/rml#>
      |PREFIX rr: <http://www.w3.org/ns/r2rml#>
      |PREFIX nosql: <http://purl.org/db/nosql#>
      |PREFIX fnml: <http://semweb.mmlab.be/ns/fnml#>
      |PREFIX fno: <http://w3id.org/function/ontology#>
      |""".stripMargin
}
