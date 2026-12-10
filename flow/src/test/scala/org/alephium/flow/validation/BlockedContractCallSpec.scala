// Copyright 2018 The Alephium Authors
// This file is part of the alephium project.
//
// The library is free software: you can redistribute it and/or modify
// it under the terms of the GNU Lesser General Public License as published by
// the Free Software Foundation, either version 3 of the License, or
// (at your option) any later version.
//
// The library is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
// GNU Lesser General Public License for more details.
//
// You should have received a copy of the GNU Lesser General Public License
// along with the library. If not, see <http://www.gnu.org/licenses/>.

package org.alephium.flow.validation

import org.alephium.flow.FlowFixture
import org.alephium.flow.setting.NetworkSetting
import org.alephium.protocol.model._
import org.alephium.protocol.model.NetworkId.{AlephiumDevNet, AlephiumMainNet, AlephiumTestNet}
import org.alephium.protocol.vm.{NetworkId => _, _}
import org.alephium.util.{AlephiumSpec, AVector, TimeStamp}

class BlockedContractCallSpec extends AlephiumSpec {
  class Fixture(network: NetworkId) extends FlowFixture {
    setHardFork(HardFork.Danube)
    implicit override lazy val networkConfig: NetworkSetting =
      config.network.copy(networkId = network)

    val targetId =
      Address.contract("xEdq4HBNBDkUUAcggncMcVmH5NozPVRwSVWBBZ3GHDWF").rightValue.contractId
    val activation = TimeStamp.unsafe(1796903337964L)
    val before     = TimeStamp.unsafe(activation.millis - 1)
    val chainIndex = ChainIndex.unsafe(0, 0)
    val otherId    = ContractId.from(TransactionId.generate, 0, chainIndex.from)
    val wrapperId  = ContractId.from(TransactionId.generate, 0, chainIndex.from)
    val validator  = TxValidation.build
    val selector   = Method.Selector(1)
    val noOp =
      Method.testDefault[StatefulContext](true, 0, 0, 0, AVector(MethodSelector(selector), Return))

    def call(id: ContractId, dispatch: Instr[StatefulContext]): Method[StatefulContext] =
      noOp.copy(instrs =
        AVector(U256Const0, U256Const0, BytesConst(Val.ByteVec(id.bytes)), dispatch, Return)
      )

    def prepare(method: Method[StatefulContext]) = {
      val script = StatefulScript.unsafe(AVector(method.copy(usePreapprovedAssets = true)))
      val tx = payableCallTxTemplate(
        blockFlow,
        chainIndex,
        getGenesisLockupScript(chainIndex),
        script,
        100000,
        validation = false
      )
      val context = validator.prepareMempoolTxTemplate(tx, blockFlow).rightValue
      def install(id: ContractId, entry: Method[StatefulContext]): Unit = {
        val txId   = TransactionId.generate
        val output = ContractOutput(minimalAlphInContract, LockupScript.p2c(id), AVector.empty)
        context.groupView.worldState
          .createContractLemanUnsafe(
            id,
            StatefulContract(0, AVector(entry)).toHalfDecoded(),
            AVector.empty,
            AVector.empty,
            ContractOutputRef.from(txId, output, 0),
            output,
            txId,
            None
          )
          .rightValue
      }
      install(targetId, noOp)
      install(otherId, noOp)
      install(wrapperId, call(targetId, CallExternalBySelector(selector)))
      (tx, context)
    }

    private[validation] def admitAt(
        tx: TransactionTemplate,
        context: TxValidation.MempoolTxValidationContext,
        time: TimeStamp
    ) = validator.validatePreparedMempoolTxTemplate(
      tx,
      context.copy(blockEnv = context.blockEnv.copy(timeStamp = time))
    )
  }

  it should "reject indexed, selector and nested calls from the activation timestamp" in new Fixture(
    AlephiumMainNet
  ) {
    Seq(
      call(targetId, CallExternal(0)),
      call(targetId, CallExternalBySelector(selector)),
      call(wrapperId, CallExternal(0))
    ).foreach { method =>
      val (tx, context) = prepare(method)
      admitAt(tx, context, before) isE context.metadata
      Seq(activation, activation.plusMillisUnsafe(1)).foreach { time =>
        admitAt(tx, context, time).leftValue isE TxScriptExeFailed(
          ContractExecutionBlocked(targetId)
        )
      }
    }
  }

  it should "invalidate a block transaction with either execution flag" in new Fixture(
    AlephiumMainNet
  ) {
    val (tx, context) = prepare(call(targetId, CallExternal(0)))
    val beforeEnv     = context.blockEnv.copy(timeStamp = before)
    val atEnv         = context.blockEnv.copy(timeStamp = activation)
    val success = blockFlow
      .generateFullTx(chainIndex, context.groupView, beforeEnv, tx, tx.unsigned.scriptOpt.get, 0)
      .rightValue
    success.scriptExecutionOk is true
    context.statelessTx.scriptExecutionOk is false
    validator.checkBlockTx(chainIndex, success, context.groupView, beforeEnv, None, 0) isE ()
    Seq(success, context.statelessTx).foreach { candidate =>
      val result = validator.checkBlockTx(chainIndex, candidate, context.groupView, atEnv, None, 0)
      ValidationStatus.convert(candidate, result).leftValue isE ExistInvalidTx(
        candidate,
        BlockedContractCall
      )
    }
  }

  it should "evict a pending restricted call when assembling an activation block" in new Fixture(
    AlephiumMainNet
  ) {
    val (tx, context) = prepare(call(targetId, CallExternal(0)))
    val miner         = getGenesisLockupScript(chainIndex)
    val emptyTemplate = blockFlow.prepareBlockFlowUnsafe(chainIndex, miner)
    val pool          = blockFlow.getGrandPool()
    pool.add(chainIndex, tx, before)
    pool.size is 1
    val candidate = emptyTemplate.copy(
      templateTs = activation,
      transactions = AVector(context.statelessTx, emptyTemplate.transactions.last)
    )
    val rebuilt = blockFlow.validateTemplate(chainIndex, candidate, AVector.empty, miner).rightValue
    rebuilt.transactions.length is 1
    pool.size is 0
  }

  it should "allow identical code at another address and allow querying the target's existence" in new Fixture(
    AlephiumMainNet
  ) {
    val exists = noOp.copy(instrs =
      AVector[Instr[StatefulContext]](
        BytesConst(Val.ByteVec(targetId.bytes)),
        ContractExists,
        Assert,
        Return
      )
    )
    Seq(call(otherId, CallExternalBySelector(selector)), exists).foreach { method =>
      val (tx, context) = prepare(method)
      admitAt(tx, context, activation) isE context.metadata
    }
  }

  Seq(AlephiumTestNet, AlephiumDevNet).foreach { network =>
    it should s"allow calls to the same contract ID on ${network.verboseName}" in new Fixture(
      network
    ) {
      val (tx, context) = prepare(call(targetId, CallExternal(0)))
      admitAt(tx, context, activation) isE context.metadata
    }
  }
}
