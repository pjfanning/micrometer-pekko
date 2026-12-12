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

import org.apache.pekko.actor.{ActorCell, ActorRef, ActorSystem, Cell}
import ActorMonitors.{TrackedActor, TrackedRoutee}
import com.github.pjfanning.micrometer.pekko._
import io.micrometer.core.instrument.Meter
import org.aspectj.lang.ProceedingJoinPoint
import org.slf4j.LoggerFactory

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

trait ActorMonitor {
  def captureEnvelopeContext(): EnvelopeContext
  def processEnvelopeHandover(): Unit
  def processMessage(pjp: ProceedingJoinPoint, envelopeContext: EnvelopeContext): AnyRef
  def processFailure(failure: Throwable): Unit
  def processRestart(): Unit
  def processSystemMessage(): Unit
  def processStashed(count: Int): Unit
  def processUnstashed(): Unit
  def processUnstashed(count: Int): Unit
  def processStashCleared(): Unit
  def cleanup(): Unit
}

object ActorMonitor {

  def createActorMonitor(cell: Cell, system: ActorSystem, ref: ActorRef, parent: ActorRef, actorCellCreation: Boolean): ActorMonitor = {
    val cellInfo = CellInfo.cellInfoFor(cell, system, ref, parent, actorCellCreation)
    cellInfo.autoGroupName.foreach(cell.asInstanceOf[ActorInstrumentationAware].setAutoGroupName)

    if (cellInfo.isRouter)
      ActorMonitors.ContextPropagationOnly
    else {
      if (cellInfo.isRoutee && cellInfo.isTracked)
        createRouteeMonitor(cellInfo)
      else
        createRegularActorMonitor(cellInfo, cell)
    }
  }

  def createRegularActorMonitor(cellInfo: CellInfo, cell: Cell): ActorMonitor = {
    val actorMetrics = if (cellInfo.isTracked)
      ActorMetrics.metricsFor(cellInfo.entity, cellInfo.dispatcherName, cellInfo.actorClassName)
    else None
    val mailboxGauge = cell match {
      case actorCell: ActorCell if cellInfo.actorCellCreation =>
        actorMetrics.flatMap(MailboxNumberOfMessagesGauge.register(_, actorCell))
      case _ => None
    }
    new TrackedActor(cellInfo.entity, cellInfo.actorSystemName, actorMetrics, cellInfo.trackingGroups,
      cellInfo.actorCellCreation, cellInfo.dispatcherName, mailboxGauge)
  }

  def createRouteeMonitor(cellInfo: CellInfo): ActorMonitor = {
    RouterMonitor.routerMetricsFor(cellInfo) match {
      case Some(rm) =>
        new TrackedRoutee(cellInfo.entity, cellInfo.actorSystemName, rm, cellInfo.trackingGroups,
          cellInfo.actorCellCreation, cellInfo.dispatcherName)
      case _ =>
        new TrackedActor(cellInfo.entity, cellInfo.actorSystemName, None, cellInfo.trackingGroups,
          cellInfo.actorCellCreation, cellInfo.dispatcherName)
    }
  }
}

object ActorMonitors {

  val logger = LoggerFactory.getLogger(ActorMonitors.getClass)

  private val MailboxClosed = Int.MinValue

  val ContextPropagationOnly = new ActorMonitor {
    def captureEnvelopeContext(): EnvelopeContext = EnvelopeContext()
    def processEnvelopeHandover(): Unit = {}

    def processMessage(pjp: ProceedingJoinPoint, envelopeContext: EnvelopeContext): AnyRef = {
      pjp.proceed()
    }

    def processFailure(failure: Throwable): Unit = {}
    def processRestart(): Unit = {}
    def processSystemMessage(): Unit = {}
    def processStashed(count: Int): Unit = {}
    def processUnstashed(): Unit = {}
    def processUnstashed(count: Int): Unit = {}
    def processStashCleared(): Unit = {}
    def cleanup(): Unit = {}
  }

  class TrackedActor(val entity: Entity, actorSystemName: String, actorMetrics: Option[ActorMetrics],
      trackingGroups: List[String], actorCellCreation: Boolean, dispatcherName: String,
      mailboxGauge: Option[Meter.Id] = None)
      extends GroupMetricsTrackingActor(entity, actorSystemName, trackingGroups, actorCellCreation, dispatcherName) {

    if (logger.isDebugEnabled()) {
      logger.debug(s"tracking ${entity.name} actor: ${actorMetrics.isDefined} actor-group: ${trackingGroups}")
    }

    override def captureEnvelopeContext(): EnvelopeContext = {
      actorMetrics.foreach { am =>
        am.messages.increment()
      }
      super.captureEnvelopeContext()
    }

    def processMessage(pjp: ProceedingJoinPoint, envelopeContext: EnvelopeContext): AnyRef = {
      val timeInMailbox: Long = System.nanoTime() - envelopeContext.nanoTime

      val actorProcessingTimers = actorMetrics.map { am =>
        am.processingTime.startTimer()
      }
      val actorGroupProcessingTimers = trackingGroups.map { group =>
        ActorGroupMetrics.processingTime(group).startTimer()
      }

      try {
        pjp.proceed()
      } finally {
        actorProcessingTimers.foreach { _.close() }
        actorGroupProcessingTimers.foreach { _.close() }

        actorMetrics.foreach { am =>
          am.timeInMailbox.timer.record(timeInMailbox, TimeUnit.NANOSECONDS)
        }
        recordGroupMetrics(timeInMailbox)
      }
    }

    override def processFailure(failure: Throwable): Unit = {
      actorMetrics.foreach { am =>
        am.errors.increment()
      }
      super.processFailure(failure)
    }

    override def processRestart(): Unit = {
      actorMetrics.foreach { am =>
        am.restarts.increment()
      }
      super.processRestart()
    }

    override def processSystemMessage(): Unit = {
      actorMetrics.foreach { am =>
        am.systemMessages.increment()
      }
      super.processSystemMessage()
    }

    override protected def recordMailboxDelta(delta: Int): Unit = {
      actorMetrics.foreach { am =>
        am.mailboxSize.increment(delta.toDouble)
      }
      super.recordMailboxDelta(delta)
    }

    override protected def recordStashDelta(delta: Int): Unit = {
      actorMetrics.foreach { am =>
        am.stashSize.increment(delta.toDouble)
      }
      super.recordStashDelta(delta)
    }

    // The gauge is bound to this cell, so it has to go when the cell does. Leaving it registered would
    // report NaN once the cell is collected, and would shadow the gauge of a new actor at the same path.
    override def cleanup(): Unit = {
      mailboxGauge.foreach(MailboxNumberOfMessagesGauge.remove)
      super.cleanup()
    }

    // After the gauges have been put right, so that an actor which stops without its meters being removed
    // leaves them as it always has.
    override protected def stopped(): Unit = {
      if (MetricsConfig.removeOnStop) actorMetrics.foreach(ActorMetrics.remove(entity, _))
    }
  }

  class TrackedRoutee(val entity: Entity, actorSystemName: String, routerMetrics: RouterMetrics,
      trackingGroups: List[String], actorCellCreation: Boolean, dispatcherName: String)
      extends GroupMetricsTrackingActor(entity, actorSystemName, trackingGroups, actorCellCreation, dispatcherName) {

    if (logger.isDebugEnabled()) {
      logger.debug(s"tracking ${entity.name} router: true actor-group: ${trackingGroups} actorCellCreation: ${actorCellCreation}")
    }

    override def captureEnvelopeContext(): EnvelopeContext = {
      routerMetrics.messages.increment()
      super.captureEnvelopeContext()
    }

    def processMessage(pjp: ProceedingJoinPoint, envelopeContext: EnvelopeContext): AnyRef = {
      val timeInMailbox: Long = System.nanoTime() - envelopeContext.nanoTime

      val processingTimer = routerMetrics.processingTime.startTimer()
      val actorGroupProcessingTimers = trackingGroups.map { group =>
        ActorGroupMetrics.processingTime(group).startTimer()
      }

      try {
        pjp.proceed()
      } finally {
        processingTimer.close()
        actorGroupProcessingTimers.foreach { _.close() }
        routerMetrics.timeInMailbox.timer.record(timeInMailbox, TimeUnit.NANOSECONDS)
        recordGroupMetrics(timeInMailbox)
      }
    }

    override def processFailure(failure: Throwable): Unit = {
      routerMetrics.errors.increment()
      super.processFailure(failure)
    }

    override def processRestart(): Unit = {
      routerMetrics.restarts.increment()
      super.processRestart()
    }

    override def processSystemMessage(): Unit = {
      routerMetrics.systemMessages.increment()
      super.processSystemMessage()
    }

    override protected def recordMailboxDelta(delta: Int): Unit = {
      routerMetrics.mailboxSize.increment(delta.toDouble)
      super.recordMailboxDelta(delta)
    }

    override protected def recordStashDelta(delta: Int): Unit = {
      routerMetrics.stashSize.increment(delta.toDouble)
      super.recordStashDelta(delta)
    }
  }

  abstract class GroupMetricsTrackingActor(entity: Entity, actorSystemName: String,
      trackingGroups: List[String], actorCellCreation: Boolean, dispatcherName: String) extends ActorMonitor {
    private val closed = new AtomicBoolean(false)
    private val lastStashSize = new AtomicInteger(0)
    // What this actor currently adds to the mailbox size gauges, or MailboxClosed once it has stopped.
    private val mailboxContribution = new AtomicInteger(0)
    private val createdAt = System.nanoTime()

    if (actorCellCreation) {
      ActorSystemMetrics.actorCount(actorSystemName).increment()
      trackingGroups.foreach { group =>
        ActorGroupMetrics.actorCount(group).increment()
      }
    }

    def captureEnvelopeContext(): EnvelopeContext = {
      trackingGroups.foreach { group =>
        ActorGroupMetrics.messages(group).increment()
      }
      if (adjustMailboxContribution(1)) recordMailboxDelta(1)
      EnvelopeContext()
    }

    // The envelope was counted into the gauges by the monitor of the UnstartedCell it was first sent to.
    // This actor takes that count over, so that it is given back if the actor stops before handling the
    // message. If the actor has stopped already, it is given back straight away.
    def processEnvelopeHandover(): Unit = {
      if (!adjustMailboxContribution(1)) recordMailboxDelta(-1)
    }

    // The mailbox size gauges are shared, by every actor of a group and by successive actors at one path,
    // and are derived: up when a message is handed to the cell, down once it has been handled. A message
    // still queued when the actor stops goes to dead letters and is never handled, and one sent after that
    // is never queued at all. So each actor keeps count of what it has added, takes exactly that back out
    // when it stops, see cleanup, and adds nothing from then on.
    private def adjustMailboxContribution(delta: Int): Boolean = {
      var applied = false
      var open = true
      while (open && !applied) {
        val current = mailboxContribution.get()
        if (current == MailboxClosed) open = false
        else applied = mailboxContribution.compareAndSet(current, current + delta)
      }
      applied
    }

    protected def recordMailboxDelta(delta: Int): Unit = {
      trackingGroups.foreach { group =>
        ActorGroupMetrics.mailboxSize(group).increment(delta.toDouble)
      }
    }

    protected def recordGroupMetrics(timeInMailbox: Long): Unit = {
      trackingGroups.foreach { group =>
        ActorGroupMetrics.timeInMailbox(group).timer.record(timeInMailbox, TimeUnit.NANOSECONDS)
      }
      if (adjustMailboxContribution(-1)) recordMailboxDelta(-1)
      // Recorded for every actor, not only the tracked ones, so that the per dispatcher view covers
      // everything running on the dispatcher. That is a timer recording on every message, hence the flag.
      if (MetricsConfig.dispatcherTimeInMailboxEnabled) {
        DispatcherMetrics.timeInMailbox(dispatcherName).timer.record(timeInMailbox, TimeUnit.NANOSECONDS)
      }
    }

    def processFailure(failure: Throwable): Unit = {
      trackingGroups.foreach { group =>
        ActorGroupMetrics.errors(group).increment()
      }
    }

    def processRestart(): Unit = {
      trackingGroups.foreach { group =>
        ActorGroupMetrics.restarts(group).increment()
      }
    }

    def processSystemMessage(): Unit = {
      trackingGroups.foreach { group =>
        ActorGroupMetrics.systemMessages(group).increment()
      }
    }

    // StashSupport keeps its stash in a plain private field, so the size is followed through the
    // operations rather than read back. Clearing covers the restart path too, where preRestart unstashes
    // everything before the actor instance is replaced.
    //
    // Once the actor has stopped, whatever was left in its stash is gone with it, see cleanup, and
    // anything the actor still does to its stash while stopping is ignored.
    def processStashed(count: Int): Unit = if (!closed.get()) adjustStash(_ + count)
    def processUnstashed(): Unit = processUnstashed(1)
    def processUnstashed(count: Int): Unit = if (!closed.get()) adjustStash(size => math.max(0, size - count))
    def processStashCleared(): Unit = if (!closed.get()) adjustStash(_ => 0)

    private def adjustStash(next: Int => Int): Unit = {
      var delta = 0
      var applied = false
      while (!applied) {
        val previous = lastStashSize.get()
        val updated = next(previous)
        if (lastStashSize.compareAndSet(previous, updated)) {
          delta = updated - previous
          applied = true
        }
      }
      if (delta != 0) recordStashDelta(delta)
    }

    protected def recordStashDelta(delta: Int): Unit = {
      trackingGroups.foreach { group =>
        ActorGroupMetrics.stashSize(group).increment(delta.toDouble)
      }
    }

    def cleanup(): Unit = {
      if (actorCellCreation && closed.compareAndSet(false, true)) {
        val lifetime = System.nanoTime() - createdAt
        ActorSystemMetrics.actorCount(actorSystemName).decrement()
        trackingGroups.foreach { group =>
          ActorGroupMetrics.actorCount(group).decrement()
          ActorGroupMetrics.lifetime(group).timer.record(lifetime, TimeUnit.NANOSECONDS)
        }
        // A classic actor's stash is emptied in postStop, but a typed actor's StashBuffer is simply
        // dropped with it and the messages in it are never unstashed.
        adjustStash(_ => 0)
        // Stopping is asynchronous: the message being handled, if any, and those still queued are all
        // taken out here, and the handling of that one message then no longer counts down.
        val remaining = mailboxContribution.getAndSet(MailboxClosed)
        if (remaining != 0 && remaining != MailboxClosed) recordMailboxDelta(-remaining)
        stopped()
      }
    }

    /** Called once, when the actor's cell stops, after everything above. */
    protected def stopped(): Unit = {}

  }
}
