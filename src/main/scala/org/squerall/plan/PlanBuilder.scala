package org.squerall.plan

import org.apache.jena.graph.{Node, Triple}
import org.apache.jena.query.{Query, QueryFactory, SortCondition}
import org.apache.jena.shared.JenaException
import org.apache.jena.sparql.algebra.op._
import org.apache.jena.sparql.algebra.{Algebra, Op}
import org.apache.jena.sparql.core.Var
import org.apache.jena.sparql.expr.{E_LogicalAnd, E_LogicalNot, E_LogicalOr, E_Regex, ExprAggregator, ExprFunction2, NodeValue, Expr => JenaExpr}
import org.apache.jena.vocabulary.RDF
import org.squerall.SupportedFragment.unsupported
import org.squerall.Transformation.{Postfix, Prefix, ToNumber}
import org.squerall.{DataSource, IriTemplate, JoinTransformation, Logging, Naming, SquerallException, SupportedFragment, Transformation}

import scala.collection.JavaConverters._
import scala.util.Try

/**
 * Translates SPARQL queries to plans, starting from the algebra that Jena compiles them to.
 *
 * @param findSources sources having all the (predicate, object) pairs of a star, see Mapper.findDataSources
 */
class PlanBuilder(findSources: (String, collection.Set[(String, String)]) => Seq[DataSource]) extends Logging {

  /**
   * @param sparql          without the TRANSFORM clause, which is not standard
   * @param transformations those declared in that clause. Those of the mappings take precedence
   */
  def build(sparql: String, transformations: Seq[JoinTransformation] = Nil): Plan = {
    val query =
      try QueryFactory.create(sparql)
      catch {
        case e: JenaException => throw new SquerallException(s"Invalid query: ${e.getMessage.trim}")
      }
    SupportedFragment.check(query)
    planOf(Algebra.compile(query), transformations)
  }

  private def planOf(op: Op, transformations: Seq[JoinTransformation]): Plan = {
    val aliases = aliasesOf(op)

    // HAVING and ORDER BY use the names that Jena gives to aggregations
    def variableOf(name: Var): Variable = aliases.getOrElse(name, Variable(name.getName))

    def plan(op: Op): Plan = op match {
      case Patterns(triples) => joined(triples.distinct, transformations)
      case filter: OpFilter =>
        filter.getExprs.getList.asScala.foldLeft(plan(filter.getSubOp))((input, expr) => Filter(input, conditionOf(expr, variableOf, input.termOf)))
      case _: OpExtend | _: OpGroup => aggregate(op)
      case order: OpOrder => Sort(plan(order.getSubOp), order.getConditions.asScala.map(sortKeyOf(_, variableOf)))
      case project: OpProject => Project(plan(project.getSubOp), project.getVars.asScala.map(variableOf))
      case distinct: OpDistinct => plan(distinct.getSubOp) match {
        // Removing duplicates does not keep the order, so sort after it. SupportedFragment makes sure that the sorted
        // variables are selected, so they are still there
        case Project(Sort(input, keys), variables) => Sort(Distinct(Project(input, variables)), keys)
        case input => Distinct(input)
      }
      case reduced: OpReduced => plan(reduced.getSubOp) // Duplicates may be removed, but do not have to
      case slice: OpSlice if slice.getStart == Query.NOLIMIT => Limit(plan(slice.getSubOp), slice.getLength)
      case other => unsupported(s"the operator ${other.getName}")
    }

    /** Jena names the result of each aggregation, e.g. ?.0, and then extends the rows with the names of the query */
    def aggregate(op: Op, names: List[(Variable, JenaExpr)] = Nil): Plan = op match {
      case extend: OpExtend => aggregate(extend.getSubOp, extensionsOf(extend) ++ names)
      case group: OpGroup =>
        val aggregators = group.getAggregators.asScala
        val named = names.map { case (name, expr) =>
          aggregateColumn(name, aggregators.find(expr.isVariable && _.getVar == expr.asVar).getOrElse(unsupported(s"the expression $expr")))
        }
        // Not selected, only used by HAVING or ORDER BY
        val unnamed = aggregators.filterNot(aggregator => aliases.contains(aggregator.getVar))
          .map(aggregator => aggregateColumn(Variable(aggregator.getVar.getName), aggregator))
        Aggregate(plan(group.getSubOp), group.getGroupVars.getVars.asScala.map(variableOf), named ++ unnamed)
      case other => unsupported(s"expressions over ${other.getName}")
    }

    plan(op)
  }

  private def extensionsOf(extend: OpExtend): List[(Variable, JenaExpr)] = {
    val exprs = extend.getVarExprList
    exprs.getVars.asScala.toList.map(name => Variable(name.getName) -> exprs.getExpr(name))
  }

  /** What the query calls the variables of Jena. If it gives several names to the same one, any of them does */
  private def aliasesOf(op: Op): Map[Var, Variable] = op match {
    case extend: OpExtend =>
      aliasesOf(extend.getSubOp) ++ extensionsOf(extend).collect { case (name, expr) if expr.isVariable => expr.asVar -> name }
    case op: Op1 => aliasesOf(op.getSubOp)
    case _ => Map.empty
  }

  private def aggregateColumn(name: Variable, expr: ExprAggregator): AggregateColumn =
    // Printed as e.g. (sum ?price). Jena does not give access to the variable of all the aggregations
    expr.getAggregator.toPrefixString.stripPrefix("(").stripSuffix(")").split(" ") match {
      case Array(function, variable) if variable.startsWith("?") =>
        AggregateColumn(name, function, Variable(Naming.omitQuestionMark(variable)))
      case _ => unsupported(s"the aggregation ${expr.getAggregator}")
    }

  private def sortKeyOf(condition: SortCondition, variableOf: Var => Variable): SortKey =
    if (condition.getExpression.isVariable)
      SortKey(variableOf(condition.getExpression.asVar), ascending = condition.getDirection != Query.ORDER_DESCENDING)
    else unsupported(s"ORDER BY ${condition.getExpression}, only variables")

  private def conditionOf(expr: JenaExpr, variableOf: Var => Variable, termOf: Variable => Term): Expr = {
    def condition(expr: JenaExpr): Expr = expr match {
      case and: E_LogicalAnd => And(condition(and.getArg1), condition(and.getArg2))
      case or: E_LogicalOr => Or(condition(or.getArg1), condition(or.getArg2))
      case not: E_LogicalNot => Not(condition(not.getArg))
      case regex: E_Regex => operand(regex.getArg(1)) match {
        case variable: Variable if termOf(variable) != Plain => unsupported(s"regex on ?${variable.name}, whose values are IRIs")
        case input => Like(input, regex.getArg(2).getConstant.getString)
      }
      case comparison: ExprFunction2 =>
        val operator = Comparison.operator(comparison.getOpName)
        (iriIn(comparison.getArg1), iriIn(comparison.getArg2)) match {
          case (None, None) => compare(operand(comparison.getArg1), operator, operand(comparison.getArg2))
          case (None, Some(iri)) => compareWithIri(operand(comparison.getArg1), operator, iri)
          case (Some(iri), None) => compareWithIri(operand(comparison.getArg2), operator, iri)
          case _ => unsupported(s"FILTER $expr, comparing two constants")
        }
      case _ => unsupported(s"FILTER $expr")
    }

    def operand(expr: JenaExpr): Expr =
      if (expr.isVariable) variableOf(expr.asVar)
      else if (expr.isConstant) constantOf(expr.getConstant)
      else unsupported(s"the expression $expr")

    def iriIn(expr: JenaExpr): Option[String] =
      if (expr.isConstant && expr.getConstant.isIRI) Some(expr.getConstant.asNode.getURI) else None

    def checkIriOperator(operator: Comparison.Operator): Unit =
      if (operator != Comparison.Equal && operator != Comparison.NotEqual)
        unsupported(s"comparing IRIs with ${operator.symbol}, only with = and !=")

    def compareWithIri(operand: Expr, operator: Comparison.Operator, iri: String): Expr = {
      checkIriOperator(operator)
      operand match {
        case variable: Variable => termOf(variable) match {
          case Plain => unsupported(s"comparing ?${variable.name} with <$iri>, as the mappings do not have an rr:template for all its values")
          case IriId(template) => PlanBuilder.compareId(variable, operator, template, iri)
          case WholeIri => Comparison(variable, operator, TextConstant(iri))
        }
        case _ => unsupported(s"comparing <$iri> with something else than a variable")
      }
    }

    def compare(left: Expr, operator: Comparison.Operator, right: Expr): Expr = (left, right) match {
      case (one: Variable, other: Variable) => (termOf(one), termOf(other)) match {
        case (Plain, Plain) => Comparison(one, operator, other)
        case (Plain, _) | (_, Plain) =>
          logger.warn(s"Comparing the IDs of IRIs with plain values: ?${one.name} ${operator.symbol} ?${other.name}")
          Comparison(one, operator, other)
        case (IriId(template), IriId(otherTemplate)) =>
          checkIriOperator(operator)
          if (template == otherTemplate) Comparison(one, operator, other)
          else BooleanConstant(operator == Comparison.NotEqual)
        case (oneTerm, otherTerm) =>
          checkIriOperator(operator)
          Comparison(wholeIri(one, oneTerm), operator, wholeIri(other, otherTerm))
      }
      case (variable: Variable, constant) => checkPlain(variable, constant); Comparison(left, operator, right)
      case (constant, variable: Variable) => checkPlain(variable, constant); Comparison(left, operator, right)
      case _ => Comparison(left, operator, right)
    }

    def wholeIri(variable: Variable, term: Term): Expr = term match {
      case IriId(template) => PlanBuilder.checkWhole(template); AsText(variable, template.prefix, template.suffix)
      case _ => variable
    }

    /** It would be a mistake, as IRIs are different from any other value */
    def checkPlain(variable: Variable, constant: Expr): Unit = termOf(variable) match {
      case Plain =>
      case IriId(template) => PlanBuilder.rejectPlain(s"?${variable.name}", constant, Some(template))
      case WholeIri => PlanBuilder.rejectPlain(s"?${variable.name}", constant, None)
    }

    condition(expr)
  }

  private def constantOf(value: NodeValue): Expr =
    if (value.isNumber) {
      val text = value.asNode.getLiteralLexicalForm
      // NaN and INF are numbers too
      Try(BigDecimal(text)).map(NumberConstant).getOrElse(unsupported(s"the number $text"))
    }
    else if (value.isBoolean) BooleanConstant(value.getBoolean)
    else if (value.isString) TextConstant(value.getString)
    else unsupported(s"the constant $value")

  /** Triples of a query, grouped by subject in stars that are then joined through the variables they share */
  private def joined(triples: Seq[Triple], transformations: Seq[JoinTransformation]): Plan = {
    val subjects = triples.map(_.getSubject).distinct
    transformations.foreach(checkTransformation(_, triples))
    transformations.groupBy(t => if (t.onLeft) (t.left, t.right) else t.right).values.foreach(same =>
      if (same.size > 1)
        throw new SquerallException(s"Several transformations of the same values: ${same.mkString(", ")}. Chain them instead"))

    val stars = subjects.zipWithIndex.map { case (subject, i) => star(subject, i, triples) }
    val matching = matchingOf(stars)
    val used = matching.getOrElse(stars)
    val terms = termsOf(used)
    val plans = used.map(read(_, terms, triples, transformations))

    @scala.annotation.tailrec
    def join(left: Plan, pending: Seq[Plan]): Plan =
      if (pending.isEmpty) left
      else pending.indexWhere(_.variables.exists(left.variables.contains)) match {
        case -1 => unsupported("no variable connects all the triples")
        case next => join(Join(left, pending(next)), pending.patch(next, Nil, 1))
      }

    val plan = join(plans.head, plans.tail)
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
        PlanBuilder.rejectPlain(s"the object of ${triple.getPredicate}", constantOf(NodeValue.makeNode(triple.getObject)), Some(template))))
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
  private def matchingOf(stars: Seq[Star]): Option[Seq[Star]] = {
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
    else matchingOf(matching)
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
        case _ => WholeIri
      })
    }).toMap

  private def read(star: Star, terms: Map[Node, Term], triples: Seq[Triple], transformations: Seq[JoinTransformation]): Plan = {
    val inputs = star.sources.map(source => {
      val columns = (star.id +: star.objects.map(_._2)).zip(star.templatesIn(source))

      columns.foldLeft[Plan](scan(star, source, terms, triples, transformations)) {
        case (input, (column, (node, iris))) if node.isURI => iris match {
          case Some(template) => Filter(input, PlanBuilder.compareId(column, Comparison.Equal, template, node.getURI))
          case None => Filter(input, BooleanConstant(false))
        }
        case (input, (column, (node, _))) =>
          val value = if (node.isVariable) variableOf(node) else constantOf(NodeValue.makeNode(node))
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
      val whole = if (term == WholeIri) template.toSeq.flatMap(template => {
        PlanBuilder.checkWhole(template)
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

  /** Triple patterns, that Jena splits in several joined blocks when there are filters in between */
  private object Patterns {
    def unapply(op: Op): Option[Seq[Triple]] = op match {
      case bgp: OpBGP => Some(bgp.getPattern.getList.asScala)
      case join: OpJoin => for (left <- unapply(join.getLeft); right <- unapply(join.getRight)) yield left ++ right
      case _ => None
    }
  }
}

object PlanBuilder {

  /** Compares the IDs as text, as their type in the source is unknown */
  private def compareId(variable: Variable, operator: Comparison.Operator, template: IriTemplate, iri: String): Expr = {
    checkWhole(template)
    template.idIn(iri) match {
      case Some(id) => Comparison(AsText(variable), operator, TextConstant(id))
      case None => BooleanConstant(operator == Comparison.NotEqual)
    }
  }

  private def checkWhole(template: IriTemplate): Unit =
    if (template.hasOtherAttributes) unsupported(s"comparing whole IRIs of the rr:template $template, which has several attributes")

  private def rejectPlain(what: String, constant: Expr, template: Option[IriTemplate]): Nothing = {
    val value = constant match {
      case TextConstant(text) => text
      case NumberConstant(number) => number.toString
      case BooleanConstant(boolean) => boolean.toString
      case other => other.toString
    }
    unsupported(s"comparing $what with $value, as the mappings make IRIs of it" +
      template.fold("")(template => s". Use <${template.prefix}$value${template.suffix}> instead"))
  }
}
