/*
 * =========================================================================================
 * Copyright © 2017,2018 Workday, Inc.
 * Copyright © 2013-2017 the kamon project <http://kamon.io/>
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions
 * and limitations under the License.
 * =========================================================================================
 */
package org.apache.pekko.monitor.instrumentation

import com.github.pjfanning.micrometer.pekko.{Entity, MetricsConfig, RouterMetrics}
import org.apache.pekko.actor.{ActorCell, ActorRef, ActorRefWithCell, ActorSystem, Cell, Props, UnstartedCell}
import org.apache.pekko.routing.{Group, NoRouter, RoutedActorCell, RoutedActorRef}

case class CellInfo(entity: Entity, actorSystemName: String, isRouter: Boolean, isRoutee: Boolean, isTracked: Boolean,
    trackingGroups: List[String], actorCellCreation: Boolean, dispatcherName: String, actorClassName: String,
    router: Option[RouterInfo] = None, autoGroupName: Option[String] = None)

/**
 * What identifies a router. It is taken from the router itself for its routees too, so that a router and
 * its routees, which share one set of metrics, agree on it.
 */
case class RouterInfo(dispatcherName: String, routerClassName: String, routeeClassName: String)

object CellInfo {

  // use String instead of Class[_] to avoid requiring a runtime dependency on the pekko-actor-typed jar
  val TypedActorAdapterClassName = "org.apache.pekko.actor.typed.internal.adapter.ActorAdapter"

  def cellName(system: ActorSystem, ref: ActorRef): String =
    s"""${system.name}/${ref.path.elements.mkString("/")}"""

  // the running dispatcher where there is one. An UnstartedCell has no dispatcher of its own yet, but its
  // ref already holds the one that the ActorCell replacing it will run on, which need not be the one the
  // props asked for.
  def dispatcherNameFor(cell: Cell): String = cell match {
    case actorCell: ActorCell     => actorCell.dispatcher.id
    case unstarted: UnstartedCell => unstarted.self.dispatcher.id
    case _                        => cell.props.dispatcher
  }

  // The actor class of a router's own props is pekko's RouterActor, so the routee class is taken from the
  // props that the routees are created from. A group creates no routees: it routes to actors that were
  // created elsewhere and that it only knows by path, so their class is not known.
  private def routerInfo(routerProps: Props, dispatcherName: String, routeeProps: Props): RouterInfo = {
    val routeeClassName = routerProps.routerConfig match {
      case _: Group => RouterMetrics.Unknown
      case _        => routeeProps.actorClass().getName
    }
    RouterInfo(dispatcherName, routerProps.routerConfig.getClass.getName, routeeClassName)
  }

  /**
   * The name of the auto group of an actor: its system for a guardian, `<system>/<name>` for a top level
   * actor and `<parent's auto group>/<simple class name>` for anything below. The ActorCell and the
   * UnstartedCell before it are both given the same name.
   */
  def autoGroupNameFor(cell: Cell, system: ActorSystem, ref: ActorRef, parent: ActorRef): String = {
    ref.path.elements.size match {
      case 0 | 1 => system.name
      case 2     => s"${system.name}/${ref.path.name}"
      case _     => s"${parentAutoGroupName(system, parent)}/${simpleClassName(cell.props.actorClass())}"
    }
  }

  // A child is created by its parent, so the parent's cell has had its name set already. A parent whose
  // cell cannot be reached, a remote one, is named by its path instead.
  private def parentAutoGroupName(system: ActorSystem, parent: ActorRef): String = {
    val fromCell = parent match {
      case withCell: ActorRefWithCell => withCell.underlying match {
          case aware: ActorInstrumentationAware => aware.autoGroupName
          case _                                => null
        }
      case _ => null
    }
    if (fromCell != null) fromCell else cellName(system, parent)
  }

  private[instrumentation] def simpleClassName(cls: Class[_]): String = {
    // getSimpleName can fail on nested Scala classes, see SI-2034, and is empty for an anonymous class
    val simpleName = try cls.getSimpleName catch { case _: InternalError => "" }
    if (simpleName.nonEmpty) simpleName
    else cls.getName.substring(cls.getName.lastIndexOf('.') + 1)
  }

  def cellInfoFor(cell: Cell, system: ActorSystem, ref: ActorRef, parent: ActorRef, actorCellCreation: Boolean): CellInfo = {
    def hasRouterProps(cell: Cell): Boolean = cell.props.deploy.routerConfig != NoRouter

    val pathString = ref.path.elements.mkString("/")
    val isTyped = cell.props.actorClass().getName == TypedActorAdapterClassName
    val isRootSupervisor = if (isTyped)
      pathString.isEmpty || pathString == "system"
    else
      pathString.isEmpty || pathString == "user" || pathString == "system"
    val isRouter = hasRouterProps(cell)
    val isRoutee = parent.isInstanceOf[RoutedActorRef]

    val name = if (isRoutee) cellName(system, parent) else cellName(system, ref)
    val category = if (isRouter || isRoutee) MetricsConfig.Router else MetricsConfig.Actor
    val entity = Entity(name, category)
    val isTracked = !isRootSupervisor && MetricsConfig.shouldTrack(category, name)
    val configuredGroups = if(isRoutee && isRootSupervisor) List() else MetricsConfig.actorShouldBeTrackedUnderGroups(name)
    val autoGroupName =
      if (MetricsConfig.autoGroupingEnabled) Some(autoGroupNameFor(cell, system, ref, parent)) else None
    // Routers and routees have the router metrics, and an actor that is tracked on its own or is in a
    // configured group is not put in an auto group as well.
    val autoGroup = autoGroupName.filter { _ =>
      !isRouter && !isRoutee && !isRootSupervisor && !isTracked && configuredGroups.isEmpty &&
        MetricsConfig.shouldTrack(MetricsConfig.ActorAutoGroups, name)
    }
    val trackingGroups = configuredGroups ++ autoGroup

    val dispatcherName = dispatcherNameFor(cell)
    val router = parent match {
      case routerRef: RoutedActorRef => Some(routerInfo(routerRef.props, routerRef.dispatcher.id, cell.props))
      case _ if isRouter =>
        val routeeProps = cell match {
          case routerCell: RoutedActorCell => routerCell.routeeProps
          case _                           => cell.props
        }
        Some(routerInfo(cell.props, dispatcherName, routeeProps))
      case _ => None
    }

    CellInfo(entity, system.name, isRouter, isRoutee, isTracked, trackingGroups, actorCellCreation,
      dispatcherName, cell.props.actorClass().getName, router, autoGroupName)
  }
}
