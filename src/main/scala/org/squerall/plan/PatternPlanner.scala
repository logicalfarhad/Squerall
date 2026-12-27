package org.squerall.plan

import org.apache.jena.graph.{Node, Triple}
import org.apache.jena.sparql.expr.NodeValue
import org.apache.jena.vocabulary.RDF
import org.squerall.SupportedFragment.unsupported
import org.squerall.Transformation.{Postfix, Prefix, ToNumber}
import org.squerall.{DataSource, IriTemplate, JoinTransformation, Logging, Naming, SquerallException, Transformation}

/**
 * Plans how to read the triple patterns of a query. Those sharing a subject form a star, which is read at once.
 *
 * @param findSources sources having all the (predicate, object) pairs of a star, see Mapper.findSources
 */
private[plan] class PatternPlanner(findSources: (String, collection.Set[(String, String)]) => Seq[DataSource]) extends Logging {

  /** Triples of a query, grouped by subject in stars that are then joined through the variables they share */
  def plan(triples: Seq[Triple], transformations: Seq[JoinTransformation]): Plan = {
    val subjects = triples.map(_.getSubject).distinct
    transformations.foreach(checkTransformation(_, triples))
    transformations.groupBy(t => if (t.onLeft) (t.left, t.right) else t.right).values.foreach(same =>
      if (same.size > 1)
        throw new SquerallException(s"Several transformations of the same values: ${same.mkString(", ")}. Chain them instead"))

    val stars = subjects.zipWithIndex.map { case (subject, i) => star(subject, i, triples) }
    val matching = keepMatchingSources(stars)
    val used = matching.getOrElse(stars)
    checkJoins(used)
    val terms = termsOf(used)
    val inputs = used.map(readStar(_, terms, triples, transformations))

    @scala.annotation.tailrec
    def join(left: Plan, pending: Seq[Plan]): Plan =
      if (pending.isEmpty) left
      else pending.indexWhere(_.variables.exists(left.variables.contains)) match {
        case -1 => unsupported("no variable connects all the triples")
        case next => join(Join(left, pending(next)), pending.patch(next, Nil, 1))
      }

    val plan = join(inputs.head, inputs.tail)
    if (matching.isDefined) plan
    else {
      logger.warn("No results, as the IRIs of the query and those of the mappings never match")
      Filter(plan, BooleanConstant(false))
    }
  }

  /**
   * Triples sharing a subject, and the sources having all of them.
   *
   * @param id      column of the subject
   * @param objects column of the object of each triple
   */
  private case class Star(subject: Node, id: Variable, objects: Seq[(Triple, Variable)], sources: Seq[DataSource]) {

    /** Subject and objects, with the template of their IRIs in a source if they are not plain values there */
    def templatesIn(source: DataSource): Seq[(Node, Option[IriTemplate])] =
      (subject -> source.idTemplate) +: objects.map { case (triple, _) => triple.getObject -> source.templates.get(iriOf(triple.getPredicate)) }

    def templatesOf(node: Node): Set[Option[IriTemplate]] =
      sources.flatMap(templatesIn).collect { case (`node`, template) => template }.toSet
  }

  private def star(subject: Node, index: Int, triples: Seq[Triple]): Star = {
    val (types, attributes) = triples.filter(_.getSubject == subject).partition(_.getPredicate == RDF.Nodes.`type`)

    val pairs = types.map(triple => Naming.RdfType -> iriOf(triple.getObject)) ++
      attributes.map(triple => iriOf(triple.getPredicate) -> triple.getObject.toString)
    val sources = findSources(subject.toString, pairs.toSet)
    if (sources.isEmpty) throw new SquerallException(s"No relevant source detected for $subject")

    // A constant, or an object that a previous predicate already has, gets a name that no query can have. It is
    // compared once read
    val id = if (subject.isVariable) variableOf(subject) else Variable(s"iri.$index")
    val objects = attributes.zipWithIndex.map { case (triple, i) =>
      val isNew = triple.getObject.isVariable && !attributes.take(i).exists(_.getObject == triple.getObject)
      triple -> (if (isNew) variableOf(triple.getObject) else Variable(s"${id.name}.$i"))
    }

    val star = Star(subject, id, objects, sources)
    objects.map(_._1).filter(_.getObject.isLiteral).foreach(triple =>
      star.templatesOf(triple.getObject).flatten.headOption.foreach(template =>
        IriRules.rejectPlain(s"the object of ${triple.getPredicate}", IriRules.constantOf(NodeValue.makeNode(triple.getObject)), Some(template))))
    (subject +: objects.map(_._1.getObject)).filter(_.isURI).foreach(iri =>
      if (star.templatesOf(iri).flatten.isEmpty)
        unsupported(s"the IRI $iri, as the mappings give plain values to that predicate. Use rr:template instead of rml:reference"))
    star
  }

  /**
   * Leaves out the sources whose IRIs cannot match the rest of the query, e.g. people when joining producers.
   *
   * @return nothing if that leaves a star without sources, so there are no results
   */
  @scala.annotation.tailrec
  private def keepMatchingSources(stars: Seq[Star]): Option[Seq[Star]] = {
    /** Templates that a variable has in all the stars using it. Plain values may match any */
    def common(variable: Node): Option[Set[IriTemplate]] = {
      val templates = stars.map(_.templatesOf(variable)).filter(_.nonEmpty)
      if (templates.exists(_.contains(None))) None else Some(templates.map(_.flatten).reduce(_ & _))
    }

    val commonTemplates = stars.flatMap(star => star.subject +: star.objects.map(_._1.getObject)).distinct
      .filter(_.isVariable).map(variable => variable -> common(variable)).toMap

    def matches(star: Star, source: DataSource): Boolean = {
      val templates = star.templatesIn(source)
      templates.forall {
        case (node, template) if node.isURI => template.exists(_.idIn(node.getURI).isDefined)
        case (node, template) if node.isVariable => commonTemplates(node).forall(common =>
          common(template.get) && templates.forall { case (other, otherTemplate) => other != node || otherTemplate == template })
        case _ => true
      }
    }

    val matching = stars.map(star => star.copy(sources = star.sources.filter(matches(star, _))))
    if (matching.exists(_.sources.isEmpty)) None
    else if (matching == stars) Some(stars)
    else keepMatchingSources(matching)
  }

  /** Variables found several times are compared */
  private def checkJoins(stars: Seq[Star]): Unit =
    stars.flatMap(star => star.subject +: star.objects.map(_._1.getObject)).filter(_.isVariable).groupBy(identity).foreach {
      case (variable, found) => if (found.size > 1) stars.flatMap(_.templatesOf(variable)).flatten.foreach(IriRules.requireOneAttribute)
    }

  private def termsOf(stars: Seq[Star]): Map[Node, Term] =
    stars.flatMap(star => star.subject +: star.objects.map(_._1.getObject)).distinct.filter(_.isVariable).map(variable => {
      val templates = stars.flatMap(_.templatesOf(variable)).distinct
      variable -> (templates match {
        case Seq(Some(template)) => IriId(template)
        case _ if templates.contains(None) =>
          if (templates.size > 1) logger.warn(s"$variable is an IRI in some mappings and a plain value in others, so only " +
            "IDs are compared. Use rr:template instead of rml:reference to compare IRIs")
          Plain
        case _ => WholeIri(templates.flatten.toSet)
      })
    }).toMap

  private def readStar(star: Star, terms: Map[Node, Term], triples: Seq[Triple], transformations: Seq[JoinTransformation]): Plan = {
    val inputs = star.sources.map(source => {
      val columns = (star.id +: star.objects.map(_._2)).zip(star.templatesIn(source))

      val scanned = scan(star, source, terms, triples, transformations)
      columns.foldLeft[Plan](scanned) {
        case (input, (column, (node, iris))) if node.isURI => iris match {
          case Some(template) => Filter(input, IriRules.compareId(column, Comparison.Equal, template, node.getURI))
          case None => Filter(input, BooleanConstant(false))
        }
        case (input, (column, (node, _))) =>
          val value = if (node.isVariable) variableOf(node) else IriRules.constantOf(NodeValue.makeNode(node))
          if (node.isLiteral) IriRules.checkNumber(s"an object of ${star.subject}", new ValueKinds().of(scanned, column), value)
          if (column == value) input else Filter(input, Comparison(column, Comparison.Equal, value))
      }
    })
    if (inputs.size == 1) inputs.head else Union(inputs)
  }

  private def scan(star: Star,
                   source: DataSource,
                   terms: Map[Node, Term],
                   triples: Seq[Triple],
                   transformations: Seq[JoinTransformation]): Scan = {
    val attributes = source.attributes.toMap

    /**
     * Only joins are transformed. Functions of the mappings take precedence over the query. A type is that of the
     * results of these functions, but queries transform values that already have it
     */
    def transformationsOf(predicate: Option[String], isJoined: Boolean, declared: Seq[JoinTransformation]): Seq[Transformation] = {
      val mapped = source.functions.filter(_.predicate == predicate).map(function => Seq(Transformation.parse(function.transformation)))
      val toNumber = predicate.flatMap(source.types.get).map(ToNumber).toSeq

      mapped.lastOption match {
        case Some(function) => if (isJoined) function ++ toNumber else Nil
        case None => toNumber ++ (if (isJoined) declared.headOption.map(_.transformations).getOrElse(Nil) else Nil)
      }
    }

    def column(variable: Variable, node: Node, attribute: String, template: Option[IriTemplate], values: Seq[Transformation]): Column = {
      val term = terms.getOrElse(node, Plain)
      val whole = if (term.isInstanceOf[WholeIri]) template.toSeq.flatMap(template => {
        IriRules.requireOneAttribute(template)
        Seq(Prefix(template.prefix)) ++ (if (template.suffix.isEmpty) Nil else Seq(Postfix(template.suffix)))
      }) else Nil
      Column(variable, attribute, values ++ whole, term)
    }

    val id = column(star.id, star.subject, source.idAttribute, source.idTemplate,
      transformationsOf(None, triples.exists(_.getObject == star.subject),
        transformations.filter(t => !t.onLeft && isVariable(star.subject, t.right))))

    val others = star.objects.map { case (triple, variable) =>
      val predicate = iriOf(triple.getPredicate)
      column(variable, triple.getObject, attributes(predicate), source.templates.get(predicate),
        transformationsOf(Some(predicate), triples.exists(_.getSubject == triple.getObject),
          transformations.filter(t => t.onLeft && isVariable(star.subject, t.left) && isVariable(triple.getObject, t.right))))
    }

    Scan(source, id +: others)
  }

  /** Ignoring a transformation would change the results, so make sure that it has an effect */
  private def checkTransformation(transformation: JoinTransformation, triples: Seq[Triple]): Unit = {
    import transformation.{left, onLeft, right}
    val links = triples.count(triple => isVariable(triple.getSubject, left) && isVariable(triple.getObject, right))

    if (links == 0 || !triples.exists(triple => isVariable(triple.getSubject, right)))
      throw new SquerallException(s"Cannot transform the join of ?$left with ?$right, the query has none")
    if (links > 1 && onLeft)
      throw new SquerallException(s"Cannot transform the join of ?$left with ?$right, as several predicates join them")
  }

  private def isVariable(node: Node, name: String): Boolean = node.isVariable && node.getName == name

  private def variableOf(node: Node): Variable = Variable(node.getName)

  /** As the mapper expects them */
  private def iriOf(node: Node): String = s"<${node.getURI}>"
}
