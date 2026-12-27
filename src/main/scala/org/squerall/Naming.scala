package org.squerall

/** Conventions on how the names of SPARQL (variables and IRIs) are written */
object Naming {

  /** How a query spells `rdf:type` once parsed */
  val RdfType = "a"

  /** E.g. ?product -> product */
  def omitQuestionMark(variable: String): String = variable.stripPrefix("?")

  /** Splits an IRI after its last '/' or '#', e.g. <http://schema.org/Offer> -> (http://schema.org/, Offer) */
  def splitIri(iri: String): (String, String) = {
    val bare = iri.stripPrefix("<").stripSuffix(">")
    bare.splitAt(math.max(bare.lastIndexOf('/'), bare.lastIndexOf('#')) + 1)
  }
}
