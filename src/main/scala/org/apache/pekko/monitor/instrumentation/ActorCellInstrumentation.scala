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

import org.apache.pekko.actor.{ActorCell, ActorRef, ActorSystem, Cell, InternalActorRef}
import org.apache.pekko.dispatch.Envelope
import org.apache.pekko.dispatch.sysmsg.SystemMessage
import org.aspectj.lang.ProceedingJoinPoint
import org.aspectj.lang.annotation._

@Aspect
class ActorCellInstrumentation {

  private def actorInstrumentation(cell: Cell): ActorMonitor =
    cell.asInstanceOf[ActorInstrumentationAware].actorInstrumentation

  @Pointcut("execution(org.apache.pekko.actor.ActorCell.new(..)) && this(cell) && args(system, ref, *, *, parent)")
  def actorCellCreation(cell: Cell, system: ActorSystem, ref: ActorRef, parent: InternalActorRef): Unit = {}

  @Pointcut("execution(org.apache.pekko.actor.UnstartedCell.new(..)) && this(cell) && args(system, ref, *, parent)")
  def repointableActorRefCreation(cell: Cell, system: ActorSystem, ref: ActorRef, parent: InternalActorRef): Unit = {}

  @After("actorCellCreation(cell, system, ref, parent)")
  def afterCreation(cell: Cell, system: ActorSystem, ref: ActorRef, parent: ActorRef): Unit = {
    cell.asInstanceOf[ActorInstrumentationAware].setActorInstrumentation(
      ActorMonitor.createActorMonitor(cell, system, ref, parent, true))
  }

  @After("repointableActorRefCreation(cell, system, ref, parent)")
  def afterRepointableActorRefCreation(cell: Cell, system: ActorSystem, ref: ActorRef, parent: ActorRef): Unit = {
    cell.asInstanceOf[ActorInstrumentationAware].setActorInstrumentation(
      ActorMonitor.createActorMonitor(cell, system, ref, parent, false))
  }

  @Pointcut("execution(* org.apache.pekko.actor.ActorCell.invoke(*)) && this(cell) && args(envelope)")
  def invokingActorBehaviourAtActorCell(cell: ActorCell, envelope: Envelope) = {}

  @Around("invokingActorBehaviourAtActorCell(cell, envelope)")
  def aroundBehaviourInvoke(pjp: ProceedingJoinPoint, cell: ActorCell, envelope: Envelope): Any = {
    actorInstrumentation(cell).processMessage(pjp, envelope.asInstanceOf[InstrumentedEnvelope].envelopeContext())
  }

  @Pointcut("execution(* org.apache.pekko.dispatch.MessageDispatcher.dispatch(..)) && args(receiver, invocation)")
  def sendMessageInActorCell(receiver: ActorCell, invocation: Envelope): Unit = {}

  @Pointcut("execution(* org.apache.pekko.actor.UnstartedCell.sendMessage(*)) && this(cell) && args(envelope)")
  def sendMessageInUnstartedActorCell(cell: Cell, envelope: Envelope): Unit = {}


  @Before("sendMessageInActorCell(receiver, invocation)")
  def beforeSendMessageInActorCell(receiver: ActorCell, invocation: Envelope): Unit = {
    setEnvelopeContext(receiver, invocation)
  }

  @Before("sendMessageInUnstartedActorCell(cell, envelope)")
  def beforeSendMessageInUnstartedActorCell(cell: Cell, envelope: Envelope): Unit = {
    setEnvelopeContext(cell, envelope)
  }

  private def setEnvelopeContext(cell: Cell, envelope: Envelope): Unit = {
    val instrumented = envelope.asInstanceOf[InstrumentedEnvelope]
    // A message sent to an actor whose RepointableActorRef still holds an UnstartedCell is captured here
    // via UnstartedCell.sendMessage, and then handed to MessageDispatcher.dispatch a second time when
    // replaceWith drains the queue into the real cell. Capturing again would count the message twice and
    // restart its time in mailbox, so the context taken at the original enqueue is kept.
    if (instrumented.envelopeContext() == EnvelopeContext.Empty) {
      instrumented.setEnvelopeContext(actorInstrumentation(cell).captureEnvelopeContext())
    } else if (cell.isInstanceOf[ActorCell]) {
      actorInstrumentation(cell).processEnvelopeHandover()
    }
  }

  // UnstartedCell.replaceWith is left alone. It hands every queued envelope to the real cell through
  // MessageDispatcher.dispatch, which is advised above, and it also drains the system messages that were
  // queued, such as a Watch. Those are kept apart from the envelopes, and an advice that used to stand in
  // for replaceWith here only knew about the envelopes, so it dropped them.

  // systemInvoke is declared on ActorCell itself rather than reaching it from one of the
  // org.apache.pekko.actor.dungeon traits, so unlike stop and handleInvokeFailure it needs no
  // Scala 2 / Scala 3 split.
  @Pointcut("execution(* org.apache.pekko.actor.ActorCell.systemInvoke(..)) && this(cell) && args(message)")
  def invokingSystemMessageAtActorCell(cell: ActorCell, message: SystemMessage): Unit = {}

  @Before("invokingSystemMessageAtActorCell(cell, message)")
  def beforeSystemMessageInvoke(cell: ActorCell, message: SystemMessage): Unit = {
    actorInstrumentation(cell).processSystemMessage()
  }

  // ActorCell.stop and ActorCell.handleInvokeFailure are advised by ActorCellLifecycleInstrumentation, which
  // has to be written differently for Scala 2 and Scala 3.
}
