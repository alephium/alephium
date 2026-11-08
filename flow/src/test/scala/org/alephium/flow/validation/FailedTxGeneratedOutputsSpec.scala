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

import org.apache.pekko.util.ByteString

import org.alephium.flow.FlowFixture
import org.alephium.flow.core.FlowUtils
import org.alephium.protocol.ALPH
import org.alephium.protocol.model._
import org.alephium.protocol.vm._
import org.alephium.ralph.Compiler
import org.alephium.util.{AlephiumSpec, AVector, TimeStamp, U256}

/** The generated outputs are not signed, so the block producer chooses them. Since Danube, the
  * generated outputs of a failed tx script must be the ones that give the remaining balances back
  * to the tx inputs.
  */
// scalastyle:off method.length
class FailedTxGeneratedOutputsSpec extends AlephiumSpec {

  trait Fixture extends FlowFixture {
    def hardForkForTest: HardFork = HardFork.Danube
    setHardFork(hardForkForTest)

    val chainIndex = ChainIndex.unsafe(0, 0)
    val groupIndex = chainIndex.from

    lazy val (senderKey, senderPublicKey, _) = genesisKeys(groupIndex.value)
    lazy val senderLockup                    = LockupScript.p2pkh(senderPublicKey)
    lazy val senderUnlock                    = UnlockScript.p2pkh(senderPublicKey)
    lazy val minerLockup: LockupScript.Asset = LockupScript.p2pkh(groupIndex.generateKey._2)
    lazy val validation                      = BlockValidation.build(blockFlow)

    val gasAmount = GasBox.unsafe(100000)
    val gasFee    = nonCoinbaseMinGasPrice * gasAmount
    val approved  = ALPH.alph(10)
    val script    = StatefulScript.alwaysFail

    lazy val utxo = getUtxos(senderLockup).maxBy(_.output.amount.v)

    // The script fails, and the approved assets go back to the sender
    lazy val honestTx = {
      val amount = utxo.output.amount.subUnsafe(gasFee).subUnsafe(approved)
      val unsigned = UnsignedTransaction(
        Some(script),
        AVector(TxInput(utxo.ref, senderUnlock)),
        AVector(plainOutput(amount, senderLockup))
      ).copy(gasAmount = gasAmount)
      val template = TransactionTemplate.from(unsigned, senderKey)
      FlowUtils.convertFailedScriptTx(AVector(utxo.output), template, script).get
    }

    def getUtxos(lockup: LockupScript.Asset) = {
      blockFlow.getUsableUtxos(lockup, defaultUtxoLimit).rightValue
    }

    def plainOutput(amount: U256, lockup: LockupScript.Asset): AssetOutput = {
      AssetOutput(amount, lockup, TimeStamp.zero, AVector.empty, ByteString.empty)
    }

    def updateOutputs(tx: Transaction)(f: AssetOutput => AssetOutput): Transaction = {
      tx.copy(generatedOutputs = tx.generatedOutputs.map[TxOutput] {
        case output: AssetOutput => f(output)
        case output              => output
      })
    }

    def sendToMiner(tx: Transaction): Transaction = {
      updateOutputs(tx)(_.copy(lockupScript = minerLockup))
    }

    def mine(txs: Transaction*): Block = {
      val deps     = blockFlow.getBestDeps(chainIndex, hardForkForTest)
      val parentTs = blockFlow.getBlockHeaderUnsafe(deps.parentHash(chainIndex)).timestamp
      val blockTs  = FlowUtils.nextTimeStamp(parentTs)
      mineWithoutCoinbase(blockFlow, chainIndex, AVector.from(txs), blockTs)
    }

    def validate(txs: Transaction*) = validation.validate(mine(txs: _*), blockFlow)
  }

  it should "accept the honest generated outputs of a failed tx script" in new Fixture {
    honestTx.scriptExecutionOk is false
    honestTx.generatedOutputs.length is 1
    honestTx.generatedOutputs.head.lockupScript is senderLockup
    honestTx.generatedOutputs.head.amount is approved

    val block = mine(honestTx)
    validation.validate(block, blockFlow).isRight is true
    addAndCheck(blockFlow, block)
    getUtxos(senderLockup).exists(_.output.amount == approved) is true
  }

  it should "reject changed generated outputs of a failed tx script" in new Fixture {
    def test(tx: Transaction) = {
      tx.id is honestTx.id
      tx.inputSignatures is honestTx.inputSignatures
      validate(tx).leftValue isE ExistInvalidTx(tx, InvalidGeneratedOutputs)
    }

    info("another owner")
    test(sendToMiner(honestTx))

    info("another lock time")
    test(updateOutputs(honestTx)(_.copy(lockTime = TimeStamp.now().plusHoursUnsafe(1))))
  }

  it should "reject changed token outputs of a failed tx script" in new Fixture {
    val (contractId, _, _) = createContract(
      """
        |Contract Foo() {
        |  pub fn foo() -> () {
        |    return
        |  }
        |}
        |""".stripMargin,
      tokenIssuanceInfo = Some(TokenIssuance.Info(Val.U256(U256.unsafe(1000)), Some(senderLockup))),
      chainIndex = chainIndex
    )

    val utxos     = getUtxos(senderLockup)
    val tokenUtxo = utxos.find(_.output.tokens.nonEmpty).get
    val alphUtxo  = utxos.filter(_.output.tokens.isEmpty).maxBy(_.output.amount.v)
    tokenUtxo.output.tokens is AVector((TokenId.from(contractId), U256.unsafe(1000)))

    val total  = tokenUtxo.output.amount.addUnsafe(alphUtxo.output.amount)
    val change = plainOutput(total.subUnsafe(gasFee).subUnsafe(ALPH.oneAlph), senderLockup)
    val unsigned = UnsignedTransaction(
      Some(script),
      AVector(TxInput(alphUtxo.ref, senderUnlock), TxInput(tokenUtxo.ref, senderUnlock)),
      AVector(change)
    ).copy(gasAmount = gasAmount)
    val template   = TransactionTemplate.from(unsigned, senderKey)
    val preOutputs = AVector(alphUtxo.output, tokenUtxo.output)
    val failedTx   = FlowUtils.convertFailedScriptTx(preOutputs, template, script).get
    failedTx.generatedOutputs.exists(_.tokens.nonEmpty) is true

    validate(failedTx).isRight is true
    val tx = sendToMiner(failedTx)
    validate(tx).leftValue isE ExistInvalidTx(tx, InvalidGeneratedOutputs)
  }

  it should "accept only the outputs of the block assembly when a valid tx fails" in new Fixture {
    val contractCode =
      s"""
         |Contract Shop(mut open: Bool) {
         |  @using(updateFields = true, checkExternalCaller = false)
         |  pub fn close() -> () {
         |    open = false
         |  }
         |
         |  @using(preapprovedAssets = true, assetsInContract = true, checkExternalCaller = false)
         |  pub fn buy(buyer: Address) -> () {
         |    assert!(open, 0)
         |    transferTokenToSelf!(buyer, ALPH, 10 alph)
         |  }
         |}
         |""".stripMargin
    val (contractId, _, _) = createContract(
      contractCode,
      initialMutState = AVector[Val](Val.True),
      chainIndex = chainIndex
    )
    val contractHex = contractId.toHexString

    val (buyerKey, buyerPublicKey) = groupIndex.generateKey
    val buyerLockup                = LockupScript.p2pkh(buyerPublicKey)
    addAndCheck(blockFlow, transfer(blockFlow, senderKey, buyerPublicKey, ALPH.alph(100)))
    val buyerUtxo = getUtxos(buyerLockup).head

    val buyScript = Compiler
      .compileTxScript(
        s"""
           |TxScript Main {
           |  Shop(#$contractHex).buy{callerAddress!() -> ALPH: 10 alph}(callerAddress!())
           |}
           |$contractCode
           |""".stripMargin
      )
      .rightValue
    val buyChange = buyerUtxo.output.amount.subUnsafe(gasFee).subUnsafe(approved)
    val buyUnsigned = UnsignedTransaction(
      Some(buyScript),
      AVector(TxInput(buyerUtxo.ref, UnlockScript.p2pkh(buyerPublicKey))),
      AVector(plainOutput(buyChange, buyerLockup))
    ).copy(gasAmount = gasAmount)
    val buyTemplate = TransactionTemplate.from(buyUnsigned, buyerKey)

    info("the tx is valid for the mempool")
    TxValidation.build.validateMempoolTxTemplate(buyTemplate, blockFlow) isE ()

    info("a state change makes the script of the tx fail")
    val closeScript = Compiler
      .compileTxScript(
        s"""
           |@using(preapprovedAssets = false)
           |TxScript Close {
           |  Shop(#$contractHex).close()
           |}
           |$contractCode
           |""".stripMargin
      )
      .rightValue
    val senderUtxo = getUtxos(senderLockup).maxBy(_.output.amount.v)
    val closeUnsigned = UnsignedTransaction(
      Some(closeScript),
      AVector(TxInput(senderUtxo.ref, senderUnlock)),
      AVector(plainOutput(senderUtxo.output.amount.subUnsafe(gasFee), senderLockup))
    ).copy(gasAmount = gasAmount)
    addAndCheck(blockFlow, mine(Transaction.from(closeUnsigned, senderKey)))

    info("the block assembly builds a valid failed tx")
    val groupView = blockFlow.getMutableGroupView(groupIndex).rightValue
    val blockEnv  = blockFlow.getDryrunBlockEnv(chainIndex).rightValue
    val failedTx = blockFlow
      .generateFullTx(chainIndex, groupView, blockEnv, buyTemplate, buyScript, 0)
      .rightValue
    failedTx.scriptExecutionOk is false
    failedTx.generatedOutputs.length is 1
    validate(failedTx).isRight is true

    info("other generated outputs are not valid")
    val tx = sendToMiner(failedTx)
    validate(tx).leftValue isE ExistInvalidTx(tx, InvalidGeneratedOutputs)
  }

  trait NoHonestOutputsFixture extends Fixture {
    // The honest conversion can not give the assets of a third party output back to the inputs
    lazy val tx = {
      val amount = utxo.output.amount.subUnsafe(gasFee).subUnsafe(ALPH.oneAlph)
      val unsigned = UnsignedTransaction(
        Some(script),
        AVector(TxInput(utxo.ref, senderUnlock)),
        AVector(plainOutput(amount, senderLockup), plainOutput(ALPH.oneAlph, minerLockup))
      ).copy(gasAmount = gasAmount)
      val template = TransactionTemplate.from(unsigned, senderKey)
      FlowUtils.convertFailedScriptTx(AVector(utxo.output), template, script) is None
      Transaction(
        unsigned,
        scriptExecutionOk = false,
        AVector.empty,
        AVector.empty,
        template.inputSignatures,
        template.scriptSignatures
      )
    }
  }

  it should "reject a failed tx script without honest generated outputs" in
    new NoHonestOutputsFixture {
      validate(tx).leftValue isE ExistInvalidTx(tx, InvalidRemainingBalancesForFailedScriptTx)
    }

  it should "not check the generated outputs of a failed tx script before Danube" in {
    new Fixture {
      override def hardForkForTest: HardFork = HardFork.Rhone
      validate(sendToMiner(honestTx)).isRight is true
    }

    new NoHonestOutputsFixture {
      override def hardForkForTest: HardFork = HardFork.Rhone
      validate(tx).isRight is true
    }
  }

  it should "reject a non-coinbase tx without inputs" in new Fixture {
    val contractAmount = ALPH.alph(100)
    val (_, contractOutputRef, _) = createContract(
      """
        |Contract Foo() {
        |  pub fn foo() -> () {
        |    return
        |  }
        |}
        |""".stripMargin,
      initialAttoAlphAmount = contractAmount,
      chainIndex = chainIndex
    )
    val unsigned = UnsignedTransaction(
      Some(script),
      AVector.empty[TxInput],
      AVector.empty[AssetOutput]
    ).copy(gasAmount = gasAmount)
    val tx = Transaction(
      unsigned,
      scriptExecutionOk = false,
      AVector(contractOutputRef),
      AVector[TxOutput](plainOutput(contractAmount.subUnsafe(gasFee), minerLockup)),
      AVector.empty,
      AVector.empty
    )

    validate(tx).leftValue isE ExistInvalidTx(tx, NoInputs)
  }
}
// scalastyle:on method.length
