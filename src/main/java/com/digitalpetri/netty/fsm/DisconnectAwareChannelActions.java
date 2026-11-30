/*
 * Copyright (c) 2026 Kevin Herron
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package com.digitalpetri.netty.fsm;

import com.digitalpetri.fsm.FsmContext;
import io.netty.channel.Channel;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * {@link ChannelActions} whose connect attempts can be told that a disconnect is waiting for
 * them.
 *
 * <p>The state machine waits for a pending connect attempt to end before it disconnects. For
 * {@link ChannelActions}, nothing tells the attempt that a disconnect is waiting. Implement this
 * interface when an attempt can stay pending for a long time, e.g. while it waits for a peer to
 * connect to it, so it can end itself instead.
 */
public interface DisconnectAwareChannelActions extends ChannelActions {

  /**
   * Bootstrap a new {@link Channel}, as {@link #connect(FsmContext)} does, for a connect attempt
   * that a disconnect can end early.
   *
   * <p>For an implementation of this interface, the state machine calls this method, not
   * {@link #connect(FsmContext)}, for each connect attempt.
   *
   * <p>{@code disconnectRequested} belongs to this attempt alone. It completes normally, with
   * {@code null}, the first time the state machine evaluates a disconnect and shelves it while
   * this attempt is pending. That can happen before this method is called or while it runs, in
   * which case {@code disconnectRequested} is already complete when the implementation subscribes
   * to it. It can also happen after the returned future has completed, before the state machine
   * has evaluated the attempt's result. It never completes if the attempt ends without a
   * disconnect being shelved behind it.
   *
   * <p>The shelved disconnect waits until the returned future completes. On the signal, the
   * implementation can release what the attempt holds, e.g. close its socket, and then complete
   * the returned future, successfully or not. The state machine doesn't go on until it does.
   *
   * <p>The state machine completes {@code disconnectRequested} on its own thread, while it holds
   * its lock. A dependent that runs synchronously runs right then, under that lock, so subscribe
   * with an async method and an executor of your own, e.g.
   * {@code whenCompleteAsync(action, executor)}. That executor's {@code execute} is also called
   * under the lock, so it must accept the task without blocking and must not reject it. A blocking
   * submission holds the state machine's lock, and a rejected one fails the dependent stage
   * without running the action, which leaves the attempt waiting for a signal it never sees.
   *
   * <p>A callback can run after its attempt has ended, e.g. when it was queued behind the
   * attempt's result. It must act only on the attempt whose {@code disconnectRequested} it
   * subscribed to.
   *
   * @param ctx the {@link FsmContext}.
   * @param disconnectRequested a read-only stage that completes normally when a disconnect is
   *     shelved behind this attempt.
   * @return a {@link CompletableFuture} that completes successfully when the Channel is ready to
   *     use or completes exceptionally if the Channel could not be created or made ready to use for
   *     any reason.
   */
  CompletableFuture<Channel> connect(
      FsmContext<State, Event> ctx,
      CompletionStage<Void> disconnectRequested
  );

}
