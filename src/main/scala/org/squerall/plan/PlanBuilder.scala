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
import org.squerall.Transformation.ToNumber
import org.squerall.{DataSource, JoinTransformation, Naming, SquerallException, SupportedFragment, Transformation}

import scala.collection.JavaConverters._
import scala.util.Try

/**
 * Translates SPARQL queries to plans, starting from the algebra that Jena compiles them to.
 *
 * @param findSources sources having all the (predicate, object) pairs of a star, see Mapper.findDataSources
 */
class PlanBuilder(findSources: (String, collection.Set[(String, String)]) => Seq[DataSource]) {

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
        filter.getExprs.getList.asScala.foldLeft(plan(filter.getSubOp))((input, expr) => Filter(input, conditionOf(expr, variableOf)))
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

  private def conditionOf(expr: JenaExpr, variableOf: Var => Variable): Expr = {
    def condition(expr: JenaExpr): Expr = expr match {
      case and: E_LogicalAnd => And(condition(and.getArg1), condition(and.getArg2))
      case or: E_LogicalOr => Or(condition(or.getArg1), condition(or.getArg2))
      case not: E_LogicalNot => Not(condition(not.getArg))
      case regex: E_Regex => Like(operand(regex.getArg(1)), regex.getArg(2).getConstant.getString)
      case comparison: ExprFunction2 =>
        Comparison(operand(comparison.getArg1), Comparison.operator(comparison.getOpName), operand(comparison.getArg2))
      case _ => unsupported(s"FILTER $expr")
    }

    def operand(expr: JenaExpr): Expr =
      if (expr.isVariable) variableOf(expr.asVar)
      else if (expr.isConstant) constantOf(expr.getConstant)
      else unsupported(s"the expression $expr")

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

    val stars = subjects.map(subject => star(subject, triples, transformations))

    @scala.annotation.tailrec
    def join(left: Plan, pending: Seq[Plan]): Plan =
      if (pending.isEmpty) left
      else pending.indexWhere(_.variables.exists(left.variables.contains)) match {
        case -1 => unsupported("no variable connects all the triples")
        case next => join(Join(left, pending(next)), pending.patch(next, Nil, 1))
      }

    join(stars.head, stars.tail)
  }

  private def star(subject: Node, triples: Seq[Triple], transformations: Seq[JoinTransformation]): Plan = {
    val (types, attributes) = triples.filter(_.getSubject == subject).partition(_.getPredicate == RDF.Nodes.`type`)

    val pairs = types.map(triple => Naming.RdfType -> iriOf(triple.getObject)) ++
      attributes.map(triple => iriOf(triple.getPredicate) -> triple.getObject.toString)
    val sources = findSources(subject.toString, pairs.toSet)
    if (sources.isEmpty) throw new SquerallException(s"No relevant source detected for $subject")

    // An object that is a constant, or that a previous predicate already has, gets a name that no query can have. It is
    // compared once read
    val objects = attributes.zipWithIndex.map { case (triple, i) =>
      val isNew = triple.getObject.isVariable && !attributes.take(i).exists(_.getObject == triple.getObject)
      triple -> (if (isNew) variableOf(triple.getObject) else Variable(s"${subject.getName}.$i"))
    }

    val scans = sources.map(source => scan(subject, objects, source, triples, transformations))
    val data = if (scans.size == 1) scans.head else Union(scans)

    objects.foldLeft(data) { case (input, (triple, variable)) =>
      val value = if (triple.getObject.isVariable) variableOf(triple.getObject) else constantOf(NodeValue.makeNode(triple.getObject))
      if (variable == value) input else Filter(input, Comparison(variable, Comparison.Equal, value))
    }
  }

  private def scan(subject: Node,
                   objects: Seq[(Triple, Variable)],
                   source: DataSource,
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

    val id = Column(variableOf(subject), source.idAttribute,
      transformationsOf(None, triples.exists(_.getObject == subject), transformations.filter(t => !t.onLeft && t.right == subject.getName)))

    val others = objects.map { case (triple, variable) =>
      val predicate = iriOf(triple.getPredicate)
      Column(variable, attributes(predicate),
        transformationsOf(Some(predicate), triples.exists(_.getSubject == triple.getObject),
          transformations.filter(t => t.onLeft && t.left == subject.getName && isVariable(triple.getObject, t.right))))
    }

    Scan(source, id +: others)
  }

  /** Ignoring a transformation would change the results, so make sure that it has an effect */
  private def checkTransformation(transformation: JoinTransformation, triples: Seq[Triple]): Unit = {
    import transformation.{left, onLeft, right}
    val links = triples.count(triple => triple.getSubject.getName == left && isVariable(triple.getObject, right))

    if (links == 0 || !triples.exists(_.getSubject.getName == right))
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
