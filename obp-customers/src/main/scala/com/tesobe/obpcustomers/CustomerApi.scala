package com.tesobe.obpcustomers

import com.tesobe.obpservicekit.{ApiError, HttpApi, ObpIdentity, Response, Route}

case class RelatedCustomerJson(customer_link_id: String, customer_id: String, bank_id: String, legal_name: String, relationship: String)
case class CustomerNetworkJson(customer_id: String, bank_id: String, legal_name: String, links_to: List[RelatedCustomerJson],
                               linked_from: List[RelatedCustomerJson], child_customer_ids: List[String], account_ids: List[String])
case class PendingAgentJson(agent_id: String, agent_number: String, legal_name: String, mobile_phone_number: String, account_ids: List[String])
case class PendingAgentsJson(bank_id: String, agents: List[PendingAgentJson])

/**
  * The endpoints this service adds on top of the customer endpoints of OBP-API. They are released
  * with this service, so adding one does not need a new OBP-API.
  */
class CustomerApi(store: CustomerStore, identity: ObpIdentity) {
  private val base = "/obp-customers/v1"
  private val roles = List("CanGetCustomersAtOneBank", "CanGetCustomerLinks")

  /** Both directions of a customer's links: OBP-API only lists the links a customer starts. */
  private val network = Route("GET", s"$base/banks/BANK_ID/customers/CUSTOMER_ID/network",
    "A customer's links to other customers in both directions, its child customers and its accounts", roles.mkString(" or "), { request =>
      val bankId = request.param("BANK_ID")
      identity.requireOneOf(identity.caller(request), bankId, roles)
      val customer = store.customer(request.param("CUSTOMER_ID")).filter(_.bankId == bankId)
        .getOrElse(throw new ApiError(404, CustomerStore.CustomerNotFoundByCustomerId))
      def name(id: String) = store.customer(id).map(_.legalName).getOrElse("")
      val to = store.links("customer_id" -> customer.customerId)
        .map(l => RelatedCustomerJson(l.customerLinkId, l.otherCustomerId, l.otherBankId, name(l.otherCustomerId), l.relationshipTo))
      val from = store.links("other_customer_id" -> customer.customerId)
        .map(l => RelatedCustomerJson(l.customerLinkId, l.customerId, l.bankId, name(l.customerId), l.relationshipTo))
      Response(200, HttpApi.json(CustomerNetworkJson(customer.customerId, bankId, customer.legalName, to, from,
        store.byParent(bankId, customer.customerId).map(_.customerId),
        store.accountLinks("customer_id" -> customer.customerId).map(_.accountId).distinct)))
    })

  private val agentRoles = List("CanUpdateAgentStatusAtOneBank", "CanUpdateAgentStatusAtAnyBank")

  /** The agents still to be decided on, with the accounts they are linked to: the work list of whoever confirms agents. */
  private val pendingAgents = Route("GET", s"$base/banks/BANK_ID/agents/pending",
    "The agents of the bank that are pending and not confirmed yet, with the accounts they are linked to", agentRoles.mkString(" or "), { request =>
      val bankId = request.param("BANK_ID")
      identity.requireOneOf(identity.caller(request), bankId, agentRoles)
      val pending = store.agents(bankId, ListParams(0, 0, "", "")).filter(a => a.isPendingAgent && !a.isConfirmedAgent)
      Response(200, HttpApi.json(PendingAgentsJson(bankId, pending.map(a => PendingAgentJson(a.agentId, a.number, a.legalName, a.mobileNumber,
        store.accountLinks("customer_id" -> a.agentId).map(_.accountId).distinct)))))
    })

  val routes: List[Route] = List(network, pendingAgents)
}
