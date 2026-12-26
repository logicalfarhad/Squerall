package org.squerall

/** Function that the mappings apply to the objects of a predicate, or to the subjects if there is no predicate */
case class MappedFunction(predicate: Option[String], transformation: String)

/**
 * Data source relevant to a star.
 *
 * @param attributes  attribute that each predicate of the star is mapped to
 * @param idAttribute attribute that the subjects are made of
 * @param types       of the predicates that the mappings declare as numbers. Others have the type of the source
 */
case class DataSource(path: String,
                      sourceType: String,
                      idAttribute: String,
                      attributes: Seq[(String, String)],
                      functions: Seq[MappedFunction],
                      options: Map[String, String],
                      entity: String,
                      types: Map[String, NumberType] = Map.empty)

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
