package org.squerall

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
                      templates: Map[String, IriTemplate] = Map.empty) {

  /** One of the options in the config file */
  def option(name: String): String = options.getOrElse(name,
    throw new SquerallException(s"The source '$path' needs the option '$name' in the config file"))
}
