package org.squerall

import java.net.URLDecoder
import scala.util.Try

/** Function that the mappings apply to the objects of a predicate, or to the subjects if there is no predicate */
case class MappedFunction(predicate: Option[String], transformation: String)

/**
 * Data source relevant to a star.
 *
 * @param attributes  attribute that each predicate of the star is mapped to
 * @param idAttribute attribute that the subjects are made of
 * @param types       of the predicates that the mappings declare as numbers. Others have the type of the source
 * @param idTemplate  what the IRIs of the subjects look like
 * @param templates   of the predicates whose objects are IRIs. Others are plain values
 */
case class DataSource(path: String,
                      sourceType: String,
                      idAttribute: String,
                      attributes: Seq[(String, String)],
                      functions: Seq[MappedFunction],
                      options: Map[String, String],
                      entity: String,
                      types: Map[String, NumberType] = Map.empty,
                      idTemplate: Option[IriTemplate] = None,
                      templates: Map[String, IriTemplate] = Map.empty)

/** IRIs made of an ID between two fixed texts, e.g. http://example.com/Product/{nr} whatever the name of the attribute */
case class IriTemplate(prefix: String, suffix: String) {

  /** Attributes before the ID, e.g. http://example.com/{country}/{nr}. Only the ID is known, so there is no whole IRI */
  def hasOtherAttributes: Boolean = prefix.contains("{}")

  /** ID in an IRI, if it follows the template */
  def idIn(iri: String): Option[String] =
    if (iri.length <= prefix.length + suffix.length || !iri.startsWith(prefix) || !iri.endsWith(suffix)) None
    else Some(iri.substring(prefix.length, iri.length - suffix.length)).filterNot(_.exists("/#?".contains(_)))
      .map(id => Try(URLDecoder.decode(id.replace("+", "%2B"), "UTF-8")).getOrElse(id))

  override def toString: String = s"$prefix{}$suffix"
}

/** @param sql the same in Spark and in Presto */
sealed abstract class NumberType(val sql: String)

object NumberType {

  case object Integer extends NumberType("BIGINT")

  /** Exact, with up to 28 digits before the decimal point and 10 after it */
  case object Decimal extends NumberType("DECIMAL(38, 10)")

  case object Double extends NumberType("DOUBLE")

  private val Xsd = "http://www.w3.org/2001/XMLSchema#"

  private val ByDatatype: Map[String, NumberType] =
    Map("decimal" -> Decimal, "double" -> Double, "float" -> Double).map { case (name, numberType) => (Xsd + name) -> numberType } ++
      Seq("integer", "long", "int", "short", "byte", "nonNegativeInteger", "positiveInteger", "nonPositiveInteger",
        "negativeInteger", "unsignedLong", "unsignedInt", "unsignedShort", "unsignedByte").map(name => (Xsd + name) -> Integer)

  /** @param datatype IRI, e.g. http://www.w3.org/2001/XMLSchema#integer. There is no type if it is not a number */
  def of(datatype: String): Option[NumberType] = ByDatatype.get(datatype)
}
