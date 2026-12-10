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
import org.alephium.protocol.model._
import org.alephium.protocol.vm._
import org.alephium.ralph.Compiler
import org.alephium.util.{AlephiumSpec, AVector, TimeStamp, U256}

class NewTokenValidationSpec extends AlephiumSpec {

  trait Fixture extends FlowFixture {
    setHardFork(HardFork.Danube)

    val chainIndex = ChainIndex.unsafe(0, 0)
    val groupIndex = chainIndex.from

    lazy val (senderKey, senderPublicKey, _) = genesisKeys(groupIndex.value)
    lazy val senderLockup                    = LockupScript.p2pkh(senderPublicKey)
    lazy val senderUnlock                    = UnlockScript.p2pkh(senderPublicKey)
    lazy val blockValidation                 = BlockValidation.build(blockFlow)
    lazy val txValidation                    = TxValidation.build

    val gasAmount   = GasBox.unsafe(100000)
    val gasFee      = nonCoinbaseMinGasPrice * gasAmount
    val tokenAmount = U256.unsafe(1000)
    val contractCode =
      """
        |Contract Foo() {
        |  pub fn foo() -> () {
        |    return
        |  }
        |}
        |""".stripMargin

    def getUtxos(lockup: LockupScript.Asset) = {
      blockFlow.getUsableUtxos(lockup, defaultUtxoLimit).rightValue
    }

    def createToken(issueTo: Option[LockupScript.Asset]): TokenId = {
      val issuance           = TokenIssuance.Info(Val.U256(tokenAmount), issueTo)
      val (contractId, _, _) = createContract(contractCode, tokenIssuanceInfo = Some(issuance))
      TokenId.from(contractId)
    }

    // The sender has this token in a UTXO
    lazy val tokenId = createToken(Some(senderLockup))

    // A successful tx script that spends only ALPH. The script gives the approved ALPH back to the
    // sender in a generated output.
    lazy val (scriptTx, scriptTxPreOutputs) = {
      tokenId // create the token first
      val utxo = getUtxos(senderLockup).filter(_.output.tokens.isEmpty).maxBy(_.output.amount.v)
      // An asset output with tokens must have exactly the dust amount
      val approved = dustUtxoAmount
      val script = Compiler
        .compileTxScript(
          """
            |TxScript Main {
            |  assert!(true, 0)
            |}
            |""".stripMargin
        )
        .rightValue
      val change = utxo.output.amount.subUnsafe(gasFee).subUnsafe(approved)
      val unsigned = UnsignedTransaction(
        Some(script),
        AVector(TxInput(utxo.ref, senderUnlock)),
        AVector(plainOutput(change, senderLockup))
      ).copy(gasAmount = gasAmount)
      val template  = TransactionTemplate.from(unsigned, senderKey)
      val groupView = blockFlow.getMutableGroupView(groupIndex).rightValue
      val blockEnv  = blockFlow.getDryrunBlockEnv(chainIndex).rightValue
      val tx = blockFlow
        .generateFullTx(chainIndex, groupView, blockEnv, template, script, 0)
        .rightValue
      tx.isEntryMethodPayable is true
      tx.scriptExecutionOk is true
      tx.contractInputs.isEmpty is true
      tx.generatedOutputs.length is 1
      tx.generatedOutputs.head.amount is approved
      tx.allOutputs.forall(_.tokens.isEmpty) is true
      (tx, AVector[TxOutput](utxo.output))
    }

    def plainOutput(amount: U256, lockup: LockupScript.Asset): AssetOutput = {
      AssetOutput(amount, lockup, TimeStamp.zero, AVector.empty, ByteString.empty)
    }

    def addTokenToAssetOutput(tx: Transaction, token: (TokenId, U256)): Transaction = {
      tx.copy(generatedOutputs = tx.generatedOutputs.map[TxOutput] {
        case output: AssetOutput => output.copy(tokens = output.tokens :+ token)
        case output              => output
      })
    }

    def addContractOutput(tx: Transaction, contractId: ContractId): Transaction = {
      val output =
        ContractOutput(minimalAlphInContract, LockupScript.p2c(contractId), AVector.empty)
      tx.copy(generatedOutputs = tx.generatedOutputs :+ output)
    }

    // The tx gets the token from no input
    lazy val badTx = addTokenToAssetOutput(scriptTx, tokenId -> tokenAmount)

    def mine(txs: Transaction*): Block = {
      val deps     = blockFlow.getBestDeps(chainIndex, HardFork.Danube)
      val parentTs = blockFlow.getBlockHeaderUnsafe(deps.parentHash(chainIndex)).timestamp
      val blockTs  = FlowUtils.nextTimeStamp(parentTs)
      mineWithoutCoinbase(blockFlow, chainIndex, AVector.from(txs), blockTs)
    }

    def validate(txs: Transaction*) = blockValidation.validate(mine(txs: _*), blockFlow)

    def worldState: WorldState.Cached =
      blockFlow.getMutableGroupView(groupIndex).rightValue.worldState
    def blockEnv: BlockEnv = blockFlow.getDryrunBlockEnv(chainIndex).rightValue

    def checkIssuance(
        tx: Transaction,
        issuances: AVector[(TokenId, U256)] = AVector.empty,
        preOutputs: AVector[TxOutput] = scriptTxPreOutputs,
        env: BlockEnv = blockEnv
    ) = {
      txValidation.checkTokenBalance(tx, preOutputs).flatMap { required =>
        txValidation.checkTokenIssuance(tx, required, issuances, worldState, env)
      }
    }
  }

  it should "accept the tokens that the tx issues" in new Fixture {
    info("the contract gets the new tokens")
    val contractTokenId = createToken(None)
    val contractId      = ContractId.unsafe(contractTokenId.value)
    worldState.getContractAsset(contractId).rightValue.tokens is
      AVector(contractTokenId -> tokenAmount)

    info("an address gets the new tokens")
    val addressTokenId = tokenId // create the token before the UTXO query
    getUtxos(senderLockup).exists(_.output.tokens == AVector(addressTokenId -> tokenAmount)) is true
  }

  it should "accept the tokens of the inputs" in new Fixture {
    val tx         = badTx // this creates the token first
    val tokenUtxo  = getUtxos(senderLockup).find(_.output.tokens.nonEmpty).get
    val preOutputs = scriptTxPreOutputs :+ tokenUtxo.output
    checkIssuance(tx, preOutputs = preOutputs) isE ()
  }

  it should "reject a block tx that gets a token from no input" in new Fixture {
    validate(scriptTx).isRight is true
    validate(badTx).leftValue isE ExistInvalidTx(badTx, InvalidTokenBalance)
  }

  it should "verify the issued amount before committing the new contract" in new Fixture {
    val script = contractCreation(
      Compiler.compileContract(contractCode).rightValue,
      AVector.empty,
      AVector.empty,
      senderLockup,
      minimalAlphInContract,
      Some(TokenIssuance.Info(Val.U256(tokenAmount), None))
    )
    val block = payableCall(blockFlow, chainIndex, script)
    val tx    = block.nonCoinbase.head
    val issuer = tx.generatedOutputs.iterator.collectFirst { case output: ContractOutput =>
      output.lockupScript.contractId
    }.get
    val overstated = tx.copy(generatedOutputs = tx.generatedOutputs.map[TxOutput] {
      case output: ContractOutput =>
        output.copy(tokens = AVector(TokenId.from(issuer) -> tokenAmount.addOneUnsafe()))
      case output => output
    })

    val groupView     = blockFlow.getMutableGroupView(groupIndex).rightValue
    val validationEnv = BlockEnv.from(chainIndex, block.header)
    def validateCandidate(candidate: Transaction) =
      txValidation.checkBlockTx(chainIndex, candidate, groupView, validationEnv, None, 0)

    validateCandidate(overstated).leftValue isE InvalidTokenBalance
    groupView.worldState.contractExists(issuer) isE false
    validateCandidate(tx) isE ()
    groupView.worldState.contractExists(issuer) isE true
  }

  it should "reject a new token if the tx does not create its contract" in new Fixture {
    info("the tx has no output for the contract of the token")
    checkIssuance(scriptTx) isE ()
    val issuance = AVector(tokenId -> tokenAmount)
    checkIssuance(badTx, issuance).leftValue isE InvalidTokenBalance

    info("the contract of the token existed before the tx")
    val tokenContractId = ContractId.unsafe(tokenId.value)
    worldState.contractExists(tokenContractId) isE true
    checkIssuance(
      addContractOutput(badTx, tokenContractId),
      issuance
    ).leftValue isE InvalidTokenBalance

    info("the tx creates the contract of the token")
    val newContractId = ContractId.generate
    worldState.contractExists(newContractId) isE false
    val newToken   = TokenId.from(newContractId) -> tokenAmount
    val newTokenTx = addTokenToAssetOutput(scriptTx, newToken)
    checkIssuance(newTokenTx, AVector(newToken)).leftValue isE InvalidTokenBalance
    val creation = addContractOutput(newTokenTx, newContractId)
    checkIssuance(creation).leftValue isE InvalidTokenBalance
    checkIssuance(creation, AVector(newToken)) isE ()
  }

  it should "bound aggregate outputs by the amount issued for each token" in new Fixture {
    val issuer      = ContractId.generate
    val id          = TokenId.from(issuer)
    val fixedOutput = scriptTx.unsigned.fixedOutputs.head.copy(tokens = AVector(id -> U256.One))
    val split =
      scriptTx.copy(unsigned = scriptTx.unsigned.copy(fixedOutputs = AVector(fixedOutput)))
    val tx = addContractOutput(addTokenToAssetOutput(split, id -> U256.One), issuer)

    checkIssuance(tx, AVector(id -> U256.One)).leftValue isE InvalidTokenBalance
    checkIssuance(tx, AVector(tokenId -> U256.Two)).leftValue isE InvalidTokenBalance
    checkIssuance(tx, AVector(id -> U256.One, id -> U256.One)) isE ()
    checkIssuance(tx, AVector(id -> tokenAmount)) isE ()

    val max      = addContractOutput(addTokenToAssetOutput(scriptTx, id -> U256.MaxValue), issuer)
    val belowMax = U256.MaxValue.subOneUnsafe()
    checkIssuance(max, AVector(id -> belowMax)).leftValue isE InvalidTokenBalance
    checkIssuance(max, AVector(id -> belowMax, id -> U256.One)) isE ()
  }

  it should "start the check at a fixed time on the mainnet and the testnet" in new Fixture {
    import org.alephium.protocol.model.NetworkId.{AlephiumDevNet, AlephiumMainNet, AlephiumTestNet}

    val startTs  = TxValidation.NewTokenCheckTimeStamp
    val beforeTs = TimeStamp.unsafe(startTs.millis - 1)

    info("the devnet has no old blocks")
    blockEnv.networkId is AlephiumDevNet
    TxValidation.isNewTokenCheckEnabled(blockEnv.copy(timeStamp = TimeStamp.zero)) is true

    info("the check needs the Danube upgrade")
    TxValidation.isNewTokenCheckEnabled(blockEnv.copy(hardFork = HardFork.Rhone)) is false

    Seq(AlephiumMainNet, AlephiumTestNet).foreach { networkId =>
      val oldEnv = blockEnv.copy(networkId = networkId, timeStamp = beforeTs)
      val newEnv = blockEnv.copy(networkId = networkId, timeStamp = startTs)
      TxValidation.isNewTokenCheckEnabled(oldEnv) is false
      TxValidation.isNewTokenCheckEnabled(newEnv) is true
      checkIssuance(badTx, env = oldEnv) isE ()
      checkIssuance(badTx, env = newEnv).leftValue isE InvalidTokenBalance
    }
  }
}
