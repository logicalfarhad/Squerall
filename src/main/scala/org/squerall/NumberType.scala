package org.squerall

/**
 * Type that the mappings give to numbers, with rr:datatype.
 *
 * @param sql the same in Spark and in Presto
 */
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
