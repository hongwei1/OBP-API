package com.tesobe.obpcustomers

import com.openbankproject.commons.dto._
import com.openbankproject.commons.model._
import com.tesobe.obpservicekit.{ConnectorHandler, Refused}
import org.json4s._

import java.util.{Date, UUID}

/**
  * Answers the customer calls of OBP-API's RabbitMQ connector. The links between users and
  * customers stay in OBP-API: it works out a user's customer ids itself and asks for those.
  */
class CustomerHandler(store: CustomerStore, now: () => Date = () => new Date()) extends ConnectorHandler("obp-customers") {
  import CustomerStore._

  private def notFound(id: String) = throw new Refused(404, CustomerNotFoundByCustomerId)

  override protected val calls: Map[String, JValue => InBoundTrait[_]] = Map(
    // ---- customers
    "obp_check_customer_number_available" -> { json =>
      val r = json.extract[OutBoundCheckCustomerNumberAvailable]
      InBoundCheckCustomerNumberAvailable(inbound(r.outboundAdapterCallContext), okStatus, store.numberAvailable(r.bankId.value, r.customerNumber))
    },
    "obp_create_customer" -> { json =>
      val r = json.extract[OutBoundCreateCustomer]
      InBoundCreateCustomer(inbound(r.outboundAdapterCallContext), okStatus, store.create(NewCustomer(r.bankId.value, store.randomNumber(),
        r.legalName, r.mobileNumber, r.email, r.faceImage, r.dateOfBirth, r.relationshipStatus, r.dependents, r.dobOfDependents,
        r.highestEducationAttained, r.employmentStatus, r.kycStatus, r.lastOkDate, r.creditRating, r.creditLimit, r.title, r.branchId,
        r.nameSuffix, None, None)))
    },
    "obp_create_customer_c2" -> { json =>
      val r = json.extract[OutBoundCreateCustomerC2]
      InBoundCreateCustomerC2(inbound(r.outboundAdapterCallContext), okStatus, store.create(NewCustomer(r.bankId.value, r.customerNumber,
        r.legalName, r.mobileNumber, r.email, r.faceImage, r.dateOfBirth, r.relationshipStatus, r.dependents, r.dobOfDependents,
        r.highestEducationAttained, r.employmentStatus, r.kycStatus, r.lastOkDate, r.creditRating, r.creditLimit, r.title, r.branchId,
        r.nameSuffix, Option(r.customerType), Option(r.parentCustomerId))))
    },
    "obp_get_customers" -> { json =>
      val r = json.extract[OutBoundGetCustomers]
      InBoundGetCustomers(inbound(r.outboundAdapterCallContext), okStatus, store.atBank(r.bankId.value, ListParams(r.limit, r.offset, r.fromDate, r.toDate)))
    },
    "obp_get_customers_at_all_banks" -> { json =>
      val r = json.extract[OutBoundGetCustomersAtAllBanks]
      InBoundGetCustomersAtAllBanks(inbound(r.outboundAdapterCallContext), okStatus, store.atAllBanks(ListParams(r.limit, r.offset, r.fromDate, r.toDate)))
    },
    "obp_get_customers_by_customer_types" -> { json =>
      val r = json.extract[OutBoundGetCustomersByCustomerTypes]
      InBoundGetCustomersByCustomerTypes(inbound(r.outboundAdapterCallContext), okStatus,
        store.byTypes(r.bankId.value, r.customerTypes, ListParams(r.limit, r.offset, r.fromDate, r.toDate)))
    },
    "obp_get_customers_by_parent_customer_id" -> { json =>
      val r = json.extract[OutBoundGetCustomersByParentCustomerId]
      InBoundGetCustomersByParentCustomerId(inbound(r.outboundAdapterCallContext), okStatus, store.byParent(r.bankId.value, r.parentCustomerId))
    },
    "obp_get_customers_by_customer_ids" -> { json =>
      val r = json.extract[OutBoundGetCustomersByCustomerIds]
      InBoundGetCustomersByCustomerIds(inbound(r.outboundAdapterCallContext), okStatus, store.byIds(r.customerIds))
    },
    "obp_get_customer_by_customer_id" -> { json =>
      val r = json.extract[OutBoundGetCustomerByCustomerId]
      InBoundGetCustomerByCustomerId(inbound(r.outboundAdapterCallContext), okStatus, store.customer(r.customerId).orNull)
    },
    "obp_get_customer_by_customer_id_legacy" -> { json =>
      val r = json.extract[OutBoundGetCustomerByCustomerIdLegacy]
      InBoundGetCustomerByCustomerIdLegacy(inbound(r.outboundAdapterCallContext), okStatus, store.customer(r.customerId).orNull)
    },
    "obp_get_customer_by_customer_number" -> { json =>
      val r = json.extract[OutBoundGetCustomerByCustomerNumber]
      InBoundGetCustomerByCustomerNumber(inbound(r.outboundAdapterCallContext), okStatus, store.byNumber(r.bankId.value, r.customerNumber).orNull)
    },
    "obp_get_customers_by_customer_phone_number" -> { json =>
      val r = json.extract[OutBoundGetCustomersByCustomerPhoneNumber]
      InBoundGetCustomersByCustomerPhoneNumber(inbound(r.outboundAdapterCallContext), okStatus, store.byPhone(r.bankId.value, r.phoneNumber))
    },
    "obp_get_customers_by_customer_legal_name" -> { json =>
      val r = json.extract[OutBoundGetCustomersByCustomerLegalName]
      InBoundGetCustomersByCustomerLegalName(inbound(r.outboundAdapterCallContext), okStatus, store.byLegalName(r.bankId.value, r.legalName))
    },
    "obp_update_customer_sca_data" -> { json =>
      val r = json.extract[OutBoundUpdateCustomerScaData]
      InBoundUpdateCustomerScaData(inbound(r.outboundAdapterCallContext), okStatus, store.update(r.customerId) { c =>
        c.copy(mobileNumber = r.mobileNumber.getOrElse(c.mobileNumber), email = r.email.getOrElse(c.email), number = r.customerNumber.getOrElse(c.number))
      }.getOrElse(notFound(r.customerId)))
    },
    "obp_update_customer_credit_data" -> { json =>
      val r = json.extract[OutBoundUpdateCustomerCreditData]
      InBoundUpdateCustomerCreditData(inbound(r.outboundAdapterCallContext), okStatus, store.update(r.customerId) { c =>
        c.copy(creditRating = CreditRating(r.creditRating.getOrElse(c.creditRating.rating), r.creditSource.getOrElse(c.creditRating.source)),
          creditLimit = r.creditLimit.map(l => CreditLimit(l.currency, l.amount)).getOrElse(c.creditLimit))
      }.getOrElse(notFound(r.customerId)))
    },
    "obp_update_customer_general_data" -> { json =>
      val r = json.extract[OutBoundUpdateCustomerGeneralData]
      InBoundUpdateCustomerGeneralData(inbound(r.outboundAdapterCallContext), okStatus, store.update(r.customerId) { c =>
        c.copy(legalName = r.legalName.getOrElse(c.legalName),
          faceImage = r.faceImage.map(f => CustomerFaceImage(f.date, f.url)).getOrElse(c.faceImage),
          dateOfBirth = r.dateOfBirth.getOrElse(c.dateOfBirth), relationshipStatus = r.relationshipStatus.getOrElse(c.relationshipStatus),
          dependents = r.dependents.map(Integer.valueOf).getOrElse(c.dependents),
          highestEducationAttained = r.highestEducationAttained.getOrElse(c.highestEducationAttained),
          employmentStatus = r.employmentStatus.getOrElse(c.employmentStatus), title = r.title.getOrElse(c.title),
          branchId = r.branchId.getOrElse(c.branchId), nameSuffix = r.nameSuffix.getOrElse(c.nameSuffix),
          customerType = r.customerType.orElse(c.customerType), parentCustomerId = r.parentCustomerId.orElse(c.parentCustomerId))
      }.getOrElse(notFound(r.customerId)))
    },
    // ---- attributes
    "obp_create_or_update_customer_attribute" -> { json =>
      val r = json.extract[OutBoundCreateOrUpdateCustomerAttribute]
      InBoundCreateOrUpdateCustomerAttribute(inbound(r.outboundAdapterCallContext), okStatus,
        store.saveAttribute(r.bankId, r.customerId, r.customerAttributeId, r.name, r.attributeType, r.value))
    },
    "obp_get_customer_attribute_by_id" -> { json =>
      val r = json.extract[OutBoundGetCustomerAttributeById]
      InBoundGetCustomerAttributeById(inbound(r.outboundAdapterCallContext), okStatus, store.attribute(r.customerAttributeId).orNull)
    },
    "obp_get_customer_attributes" -> { json =>
      val r = json.extract[OutBoundGetCustomerAttributes]
      InBoundGetCustomerAttributes(inbound(r.outboundAdapterCallContext), okStatus, store.attributes(r.bankId.value, r.customerId.value))
    },
    "obp_get_customer_attributes_for_customers" -> { json =>
      val r = json.extract[OutBoundGetCustomerAttributesForCustomers]
      InBoundGetCustomerAttributesForCustomers(inbound(r.outboundAdapterCallContext), okStatus,
        r.customers.map(c => CustomerAndAttribute(c, store.attributes(c.bankId, c.customerId))))
    },
    "obp_get_customer_ids_by_attribute_name_values" -> { json =>
      val r = json.extract[OutBoundGetCustomerIdsByAttributeNameValues]
      InBoundGetCustomerIdsByAttributeNameValues(inbound(r.outboundAdapterCallContext), okStatus,
        store.customerIdsByAttributes(r.bankId.value, r.nameValues))
    },
    "obp_delete_customer_attribute" -> { json =>
      val r = json.extract[OutBoundDeleteCustomerAttribute]
      InBoundDeleteCustomerAttribute(inbound(r.outboundAdapterCallContext), okStatus, store.deleteAttribute(r.customerAttributeId))
    },
    // ---- addresses
    "obp_create_customer_address" -> { json =>
      val r = json.extract[OutBoundCreateCustomerAddress]
      InBoundCreateCustomerAddress(inbound(r.outboundAdapterCallContext), okStatus, store.saveAddress(None, Some(r.customerId), r.line1, r.line2,
        r.line3, r.city, r.county, r.state, r.postcode, r.countryCode, r.tags, r.status))
    },
    "obp_get_customer_address" -> { json =>
      val r = json.extract[OutBoundGetCustomerAddress]
      InBoundGetCustomerAddress(inbound(r.outboundAdapterCallContext), okStatus, store.addresses(r.customerId))
    },
    "obp_update_customer_address" -> { json =>
      val r = json.extract[OutBoundUpdateCustomerAddress]
      InBoundUpdateCustomerAddress(inbound(r.outboundAdapterCallContext), okStatus, store.saveAddress(Some(r.customerAddressId), None, r.line1,
        r.line2, r.line3, r.city, r.county, r.state, r.postcode, r.countryCode, r.tags, r.status))
    },
    "obp_delete_customer_address" -> { json =>
      val r = json.extract[OutBoundDeleteCustomerAddress]
      InBoundDeleteCustomerAddress(inbound(r.outboundAdapterCallContext), okStatus, store.deleteAddress(r.customerAddressId))
    },
    // ---- links between customers and accounts
    "obp_create_customer_account_link" -> { json =>
      val r = json.extract[OutBoundCreateCustomerAccountLink]
      InBoundCreateCustomerAccountLink(inbound(r.outboundAdapterCallContext), okStatus, store.saveAccountLink(
        CustomerAccountLinkTraitCommons(UUID.randomUUID().toString, r.customerId, r.bankId, r.accountId, r.relationshipType)))
    },
    "obp_get_customer_account_link" -> { json =>
      val r = json.extract[OutBoundGetCustomerAccountLink]
      InBoundGetCustomerAccountLink(inbound(r.outboundAdapterCallContext), okStatus,
        store.accountLinks("customer_id" -> r.customerId, "account_id" -> r.accountId).headOption.orNull)
    },
    "obp_get_customer_account_link_by_id" -> { json =>
      val r = json.extract[OutBoundGetCustomerAccountLinkById]
      InBoundGetCustomerAccountLinkById(inbound(r.outboundAdapterCallContext), okStatus, store.accountLink(r.customerAccountLinkId).orNull)
    },
    "obp_get_customer_account_links_by_bank_id_account_id" -> { json =>
      val r = json.extract[OutBoundGetCustomerAccountLinksByBankIdAccountId]
      InBoundGetCustomerAccountLinksByBankIdAccountId(inbound(r.outboundAdapterCallContext), okStatus,
        store.accountLinks("bank_id" -> r.bankId, "account_id" -> r.accountId))
    },
    "obp_get_customer_account_links_by_customer_id" -> { json =>
      val r = json.extract[OutBoundGetCustomerAccountLinksByCustomerId]
      InBoundGetCustomerAccountLinksByCustomerId(inbound(r.outboundAdapterCallContext), okStatus, store.accountLinks("customer_id" -> r.customerId))
    },
    "obp_update_customer_account_link_by_id" -> { json =>
      val r = json.extract[OutBoundUpdateCustomerAccountLinkById]
      val link = store.accountLink(r.customerAccountLinkId).getOrElse(throw new Refused(404, CustomerAccountLinkNotFound))
      InBoundUpdateCustomerAccountLinkById(inbound(r.outboundAdapterCallContext), okStatus,
        store.saveAccountLink(link.copy(relationshipType = r.relationshipType)))
    },
    "obp_delete_customer_account_link_by_id" -> { json =>
      val r = json.extract[OutBoundDeleteCustomerAccountLinkById]
      InBoundDeleteCustomerAccountLinkById(inbound(r.outboundAdapterCallContext), okStatus, store.deleteAccountLink(r.customerAccountLinkId))
    },
    // ---- links between customers
    "obp_create_customer_link" -> { json =>
      val r = json.extract[OutBoundCreateCustomerLink]
      val at = now()
      InBoundCreateCustomerLink(inbound(r.outboundAdapterCallContext), okStatus, store.saveLink(CustomerLinkCommons(UUID.randomUUID().toString,
        r.bankId, r.customerId, r.otherBankId, r.otherCustomerId, r.relationshipTo, at, at)))
    },
    "obp_get_customer_link_by_id" -> { json =>
      val r = json.extract[OutBoundGetCustomerLinkById]
      InBoundGetCustomerLinkById(inbound(r.outboundAdapterCallContext), okStatus, store.link(r.customerLinkId).orNull)
    },
    "obp_get_customer_links_by_bank_id" -> { json =>
      val r = json.extract[OutBoundGetCustomerLinksByBankId]
      InBoundGetCustomerLinksByBankId(inbound(r.outboundAdapterCallContext), okStatus, store.links("bank_id" -> r.bankId))
    },
    "obp_get_customer_links_by_customer_id" -> { json =>
      val r = json.extract[OutBoundGetCustomerLinksByCustomerId]
      InBoundGetCustomerLinksByCustomerId(inbound(r.outboundAdapterCallContext), okStatus, store.links("customer_id" -> r.customerId))
    },
    "obp_update_customer_link_by_id" -> { json =>
      val r = json.extract[OutBoundUpdateCustomerLinkById]
      val link = store.link(r.customerLinkId).getOrElse(throw new Refused(404, CustomerLinkNotFound))
      InBoundUpdateCustomerLinkById(inbound(r.outboundAdapterCallContext), okStatus,
        store.saveLink(link.copy(relationshipTo = r.relationshipTo, dateUpdated = now())))
    },
    "obp_delete_customer_link_by_id" -> { json =>
      val r = json.extract[OutBoundDeleteCustomerLinkById]
      InBoundDeleteCustomerLinkById(inbound(r.outboundAdapterCallContext), okStatus, store.deleteLink(r.customerLinkId))
    },
    // ---- messages
    "obp_create_customer_message" -> { json =>
      val r = json.extract[OutBoundCreateCustomerMessage]
      if (store.customer(r.customer.customerId).isEmpty) notFound(r.customer.customerId)
      InBoundCreateCustomerMessage(inbound(r.outboundAdapterCallContext), okStatus, store.addMessage(r.customer.customerId, r.bankId.value,
        r.transport, r.message, r.fromDepartment, r.fromPerson))
    },
    "obp_get_customer_messages" -> { json =>
      val r = json.extract[OutBoundGetCustomerMessages]
      InBoundGetCustomerMessages(inbound(r.outboundAdapterCallContext), okStatus, store.messages(r.customer.customerId, r.bankId.value))
    },
    // ---- agents
    "obp_check_agent_number_available" -> { json =>
      val r = json.extract[OutBoundCheckAgentNumberAvailable]
      InBoundCheckAgentNumberAvailable(inbound(r.outboundAdapterCallContext), okStatus, store.numberAvailable(r.bankId.value, r.agentNumber))
    },
    "obp_create_agent" -> { json =>
      val r = json.extract[OutBoundCreateAgent]
      InBoundCreateAgent(inbound(r.outboundAdapterCallContext), okStatus, store.createAgent(r.bankId, r.legalName, r.mobileNumber, r.agentNumber))
    },
    "obp_get_agent_by_agent_id" -> { json =>
      val r = json.extract[OutBoundGetAgentByAgentId]
      InBoundGetAgentByAgentId(inbound(r.outboundAdapterCallContext), okStatus, store.agent(r.agentId).orNull)
    },
    "obp_get_agent_by_agent_number" -> { json =>
      val r = json.extract[OutBoundGetAgentByAgentNumber]
      InBoundGetAgentByAgentNumber(inbound(r.outboundAdapterCallContext), okStatus, store.agentByNumber(r.bankId.value, r.agentNumber).orNull)
    },
    "obp_get_agents" -> { json =>
      val r = json.extract[OutBoundGetAgents]
      InBoundGetAgents(inbound(r.outboundAdapterCallContext), okStatus, store.agents(r.bankId, ListParams(r.limit, r.offset, r.fromDate, r.toDate)))
    },
    "obp_update_agent_status" -> { json =>
      val r = json.extract[OutBoundUpdateAgentStatus]
      InBoundUpdateAgentStatus(inbound(r.outboundAdapterCallContext), okStatus,
        store.updateAgentStatus(r.agentId, r.isPendingAgent, r.isConfirmedAgent).orNull)
    },
    "obp_create_agent_account_link" -> { json =>
      val r = json.extract[OutBoundCreateAgentAccountLink]
      val link = store.saveAccountLink(CustomerAccountLinkTraitCommons(UUID.randomUUID().toString, r.agentId, r.bankId, r.accountId, "Owner"))
      InBoundCreateAgentAccountLink(inbound(r.outboundAdapterCallContext), okStatus,
        AgentAccountLinkTraitCommons(link.customerAccountLinkId, link.customerId, link.bankId, link.accountId))
    },
    "obp_get_agent_account_links_by_agent_id" -> { json =>
      val r = json.extract[OutBoundGetAgentAccountLinksByAgentId]
      InBoundGetAgentAccountLinksByAgentId(inbound(r.outboundAdapterCallContext), okStatus, store.accountLinks("customer_id" -> r.agnetId))
    }
  )
}
