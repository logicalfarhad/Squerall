package org.squerall

import java.net.URLDecoder
import scala.util.Try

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
