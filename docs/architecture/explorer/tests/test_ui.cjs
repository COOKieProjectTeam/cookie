/* Run: node --test docs/architecture/explorer/tests/test_ui.cjs
 *
 * Executes the unchanged browser script through its DOM events and URL entry
 * points. This small DOM records rendered markup; browser QA still owns layout,
 * focus behavior and the accessibility tree.
 */
"use strict";

const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const explorer = path.resolve(__dirname, "..");
const appScript = readFileSync(path.join(explorer, "app.js"), "utf8");
const dataScript = readFileSync(path.join(explorer, "data.js"), "utf8");

function decode(value) {
  return value.replace(/&(?:amp|lt|gt|quot|#39);/g, entity => ({
    "&amp;": "&", "&lt;": "<", "&gt;": ">", "&quot;": '"', "&#39;": "'",
  })[entity]);
}

function visibleText(markup) {
  // Raw JSON is a useful fallback, but must not mask omissions in the readable UI.
  return decode(markup.replace(/<details class="raw-schema">[\s\S]*?<\/details>/g, "")
    .replace(/<[^>]*>/g, " ")).replace(/\s+/g, " ").trim();
}

function dataSnapshot() {
  const context = vm.createContext({ window: {} });
  vm.runInContext(dataScript, context);
  return JSON.parse(JSON.stringify(context.window.ARCHITECTURE_DATA));
}

function harness(data = dataSnapshot(), initialHash = "#map") {
  const byId = new Map();
  const pending = [];
  let document;

  class Element {
    constructor(tagName = "div", attributes = {}) {
      this.tagName = tagName.toUpperCase();
      this.attributes = attributes;
      this.dataset = Object.fromEntries(Object.entries(attributes)
        .filter(([name]) => name.startsWith("data-"))
        .map(([name, value]) => [name.slice(5).replace(/-([a-z])/g, (_, c) => c.toUpperCase()), value]));
      this.listeners = new Map();
      this.innerHTML = "";
      this.textContent = "";
      this.value = "";
      this.checked = false;
      this.open = false;
      this.disabled = Object.hasOwn(attributes, "disabled");
      this.classList = { toggle() {}, add() {}, remove() {} };
    }
    addEventListener(type, listener) {
      this.listeners.set(type, [...(this.listeners.get(type) || []), listener]);
    }
    dispatchEvent(event) {
      event.target ||= this;
      event.preventDefault ||= () => { event.defaultPrevented = true; };
      for (const listener of this.listeners.get(event.type) || []) listener(event);
      return !event.defaultPrevented;
    }
    getAttribute(name) { return this.attributes[name] ?? null; }
    setAttribute(name, value) { this.attributes[name] = String(value); }
    matches(selector) {
      const tag = selector.match(/^[a-z][\w-]*/i)?.[0];
      if (tag && tag.toUpperCase() !== this.tagName) return false;
      for (const [, name] of selector.matchAll(/\.([\w-]+)/g)) {
        if (!(this.attributes.class || "").split(/\s+/).includes(name)) return false;
      }
      for (const [, name, operator, double, single, bare] of selector.matchAll(
        /\[([\w-]+)(?:(\^?=)(?:"([^"]*)"|'([^']*)'|([^\]]+)))?\]/g,
      )) {
        const actual = this.getAttribute(name);
        const expected = double ?? single ?? bare;
        if (actual === null || (operator === "=" && actual !== expected)
          || (operator === "^=" && !actual.startsWith(expected))) return false;
      }
      return true;
    }
    closest(selector) { return this.matches(selector) ? this : null; }
    querySelectorAll(selector) { return tags(this.innerHTML).filter(node => node.matches(selector)); }
    querySelector(selector) { return this.querySelectorAll(selector)[0] || null; }
    focus() { document.activeElement = this; }
    showModal() { this.open = true; }
    close() { this.open = false; }
    scrollIntoView() {}
    getBoundingClientRect() { return { top:0, bottom:100, left:0, right:100 }; }
  }

  function element(id) {
    if (!byId.has(id)) byId.set(id, new Element("div", { id }));
    return byId.get(id);
  }

  function tags(markup) {
    return [...markup.matchAll(/<([a-z][\w-]*)(\s[^>]*|)>/gi)].map(([, tag, rest]) => {
      const attributes = {};
      for (const [, name, double, single] of rest.matchAll(
        /([\w:-]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'))?/g,
      )) attributes[name] = decode(double ?? single ?? "");
      return new Element(tag, attributes);
    });
  }

  document = new Element("document");
  document.body = new Element("body");
  document.activeElement = document.body;
  document.getElementById = element;
  document.querySelectorAll = selector => [...byId.values()]
    .flatMap(node => tags(node.innerHTML)).filter(node => node.matches(selector));
  document.querySelector = selector => document.querySelectorAll(selector)[0] || null;
  const window = new Element("window");
  window.ARCHITECTURE_DATA = data;
  let hash = initialHash;
  const location = {
    get hash() { return hash; },
    set hash(value) {
      if (value !== hash) {
        hash = value;
        pending.push(() => window.dispatchEvent({ type: "hashchange" }));
      }
    },
  };
  const context = vm.createContext({
    window, document, location, URLSearchParams, console,
    setTimeout: () => 1, clearTimeout() {},
    requestAnimationFrame: callback => { pending.push(callback); },
    MouseEvent: class { constructor(type, options) { Object.assign(this, { type }, options); } },
    CSS: { escape: value => String(value) },
  });
  vm.runInContext(appScript, context, { filename: "app.js" });

  function flush() {
    for (let count = 0; pending.length; count++) {
      assert.ok(count < 30, "UI event queue should settle");
      pending.shift()();
    }
  }
  function click(selector, container = "main") {
    const target = tags(element(container).innerHTML).find(node => node.matches(selector));
    assert.ok(target, `Rendered control ${selector} exists in ${container}`);
    const event = { type: "click", target };
    document.dispatchEvent(event);
    if (!event.defaultPrevented && target.tagName === "A") location.hash = target.getAttribute("href");
    flush();
  }
  flush();
  return {
    data, element, click,
    markup: () => element("main").innerHTML,
    hash: () => location.hash,
    navigate(value) { location.hash = value; flush(); },
    togglePlan(checked) {
      element("show-planned").checked = checked;
      element("show-planned").dispatchEvent({ type: "change" });
      flush();
    },
    search(value) {
      element("search").value = value;
      element("search").dispatchEvent({ type: "input" });
      flush();
    },
  };
}

function catalogMarkup(ui) {
  return ui.markup().split('<div class="catalog-list">')[1]?.split('<article class="detail-panel">')[0] || "";
}

function eventId(ui, event) {
  return ui.data.events.filter(candidate => candidate.type === event.type).length > 1 ? event.subject : event.type;
}

function catalogIds(ui) {
  return [...catalogMarkup(ui).matchAll(/<a href="([^"]+)" class="catalog-item/g)]
    .map(([, href]) => new URLSearchParams(decode(href).split("?")[1]).get("item"));
}

function catalogGroups(ui) {
  return [...catalogMarkup(ui).matchAll(/<section class="catalog-group" data-owner="([^"]+)"[^>]*>([\s\S]*?)<\/section>/g)]
    .map(([, owner, markup]) => ({
      owner: decode(owner), markup,
      ids: [...markup.matchAll(/<a href="([^"]+)" class="catalog-item/g)]
        .map(([, href]) => new URLSearchParams(decode(href).split("?")[1]).get("item")),
    }));
}

function detailMarkup(ui) {
  return ui.markup().split('<article class="detail-panel">')[1]?.split("</article>")[0] || "";
}

function scenarioSnapshot(data) {
  return data.details.flatMap(detail => detail.flows.map(flow => ({ ...flow, service: detail.serviceId })));
}

function propertyNames(schema) {
  if (!schema || typeof schema !== "object") return [];
  return [
    ...Object.keys(schema.properties || {}),
    ...Object.values(schema.properties || {}).flatMap(propertyNames),
    ...propertyNames(schema.items),
    ...["allOf", "oneOf", "anyOf"].flatMap(key => (schema[key] || []).flatMap(propertyNames)),
  ];
}

test("deep links honor service filters across API, events and infrastructure facts", () => {
  const ui = harness();
  for (const service of ui.data.services.filter(value => value.status === "implemented")) {
    ui.navigate(`#api?service=${service.id}`);
    assert.deepEqual(catalogIds(ui).sort(),
      ui.data.operations.filter(value => value.service === service.id).map(value => value.id).sort());
    ui.navigate(`#events?service=${service.id}&plan=1`);
    assert.deepEqual(catalogIds(ui).sort(), ui.data.events
      .filter(value => value.producer === service.id || value.consumers.includes(service.id))
      .map(value => eventId(ui, value)).sort());
  }
  ui.navigate("#facts?service=infrastructure");
  const shownFacts = [...ui.markup().matchAll(/class="fact" id="fact-([^"]+)"/g)].map(([, id]) => id);
  assert.deepEqual(shownFacts.sort(),
    ui.data.details.find(value => value.serviceId === "infrastructure").facts.map(value => value.id).sort());
  ui.navigate("#unknown?service=nonexistent");
  assert.match(ui.markup(), /<h1>Карта системы<\/h1>/);
});

test("catalogs group every item once by its owner and distinguish API visibility", () => {
  const ui = harness();
  const catalogs = [
    ["api", ui.data.operations.map(operation => ({ id: operation.id, owner: operation.service }))],
    ["events", ui.data.events.map(event => ({ id: eventId(ui, event), owner: event.producer }))],
    ["flows", scenarioSnapshot(ui.data).map(flow => ({ id: flow.id, owner: flow.service }))],
  ];
  for (const [view, expected] of catalogs) {
    ui.navigate(`#${view}?plan=1`);
    const groups = catalogGroups(ui);
    assert.deepEqual(groups.map(group => group.owner).sort(), [...new Set(expected.map(item => item.owner))].sort());
    assert.deepEqual(groups.flatMap(group => group.ids).sort(), expected.map(item => item.id).sort(),
      `${view}: no missing or duplicated entries`);
    for (const group of groups) {
      assert.deepEqual(group.ids.sort(), expected.filter(item => item.owner === group.owner).map(item => item.id).sort(),
        `${view}: items belong to their group`);
      if (view === "api") {
        const subgroups = [...group.markup.matchAll(/<h3 class="catalog-subheading">[\s\S]*?<\/h3>([\s\S]*?)(?=<h3 class="catalog-subheading">|$)/g)];
        const orderedVisibility = ["public", "browser", "operator", "workload", "internal"];
        const expectedSubgroups = orderedVisibility.map(visibility =>
          ui.data.operations.filter(operation => operation.service === group.owner && operation.visibility === visibility)
            .map(operation => operation.id)).filter(ids => ids.length);
        assert.equal(subgroups.length, expectedSubgroups.length);
        const actual = subgroups.map(([, markup]) => [...markup.matchAll(/<a href="([^"]+)"/g)]
          .map(([, href]) => new URLSearchParams(decode(href).split("?")[1]).get("item")));
        assert.deepEqual(actual, expectedSubgroups,
          "Each transport has a separate list");
      }
    }
  }
});

test("visible service filters select, survive reload and reset each catalog", () => {
  const ui = harness();
  const scenarios = scenarioSnapshot(ui.data);
  for (const view of ["api", "events", "flows"]) {
    const expected = service => view === "api"
      ? ui.data.operations.filter(item => !service || item.service === service).map(item => item.id)
      : view === "events"
        ? ui.data.events.filter(item => item.status === "implemented"
          && (!service || item.producer === service || item.consumers.includes(service))).map(item => eventId(ui, item))
        : scenarios.filter(item => !service || item.service === service).map(item => item.id);
    ui.navigate(`#${view}`);
    for (const service of view === "flows" ? ["identity", "notification", "infrastructure"] : ["identity", "notification"]) {
      ui.click(`[data-action="catalog-filter"][data-service="${service}"]`);
      assert.deepEqual(catalogIds(ui).sort(), expected(service).sort(), `${view}: ${service}`);
      const params = new URLSearchParams(ui.hash().split("?")[1]);
      assert.equal(params.get("service"), service);
      assert.equal(params.get("item"), null, "Changing the service clears the old selection");
      assert.equal(params.get("direction"), null, "Default direction is omitted from URLs");
      assert.match(ui.markup(), new RegExp(`data-action="catalog-filter" data-service="${service}" aria-pressed="true"`));
      assert.deepEqual(catalogIds(harness(ui.data, ui.hash())), catalogIds(ui), "Shared URL restores the selection");
    }
    ui.click('[data-action="catalog-filter"][data-service=""]');
    assert.equal(new URLSearchParams(ui.hash().split("?")[1]).get("service"), null);
    assert.deepEqual(catalogIds(ui).sort(), expected("").sort());
  }
});

test("event filters distinguish publishing and consuming, including empty results", () => {
  const ui = harness();
  ui.navigate("#events?plan=1");
  for (const service of ["identity", "notification", "progress", "media"]) {
    ui.click(`[data-action="catalog-filter"][data-service="${service}"]`);
    for (const direction of ["published", "consumed", "all"]) {
      ui.click(`[data-action="event-direction"][data-direction="${direction}"]`);
      const expected = ui.data.events.filter(event =>
        (direction !== "consumed" && event.producer === service)
        || (direction !== "published" && event.consumers.includes(service)));
      assert.deepEqual(catalogIds(ui).sort(), expected.map(event => eventId(ui, event)).sort(), `${service}: ${direction}`);
      const params = new URLSearchParams(ui.hash().split("?")[1]);
      assert.equal(params.get("direction"), direction === "all" ? null : direction);
      assert.deepEqual(catalogIds(harness(ui.data, ui.hash())), catalogIds(ui));
      if (!expected.length) assert.doesNotMatch(detailMarkup(ui), /<h2><code>/,
        "No stale event detail is shown for an empty direction");
    }
  }
  ui.click('[data-action="event-direction"][data-direction="consumed"]');
  ui.click('[data-action="catalog-filter"][data-service=""]');
  assert.equal(new URLSearchParams(ui.hash().split("?")[1]).get("direction"), null);
  assert.doesNotMatch(ui.markup(), /data-action="event-direction"/, "Direction requires a selected service");
  assert.deepEqual(catalogIds(ui).sort(), ui.data.events.map(event => eventId(ui, event)).sort());
  const noService = harness(ui.data, "#events?direction=consumed&plan=1");
  assert.deepEqual(catalogIds(noService).sort(), ui.data.events.map(event => eventId(ui, event)).sort());
});

test("an item outside the chosen service never replaces the filtered detail", () => {
  const data = dataSnapshot();
  const identityOperation = data.operations.find(operation => operation.service === "identity");
  const notificationOperation = data.operations.find(operation => operation.service === "notification");
  const status = Object.keys(notificationOperation.responses)[0];
  identityOperation.responses[status] = { description: "OUTSIDE_FILTER_RESPONSE" };
  notificationOperation.responses[status] = { description: "SELECTED_SERVICE_RESPONSE" };
  const ui = harness(data, `#api?service=notification&item=${identityOperation.id}`);
  assert.ok(!catalogIds(ui).includes(identityOperation.id));
  assert.ok(visibleText(detailMarkup(ui)).includes(notificationOperation.id));
  assert.ok(!visibleText(detailMarkup(ui)).includes(identityOperation.id));
  ui.click(`[data-action="response"][data-response="${status}"]`);
  assert.ok(visibleText(ui.element("response-body").innerHTML).includes("SELECTED_SERVICE_RESPONSE"),
    "Response switching uses the rendered fallback operation, not the stale URL item");
  assert.doesNotMatch(ui.element("response-body").innerHTML, /OUTSIDE_FILTER_RESPONSE/);

  const identityFlow = scenarioSnapshot(data).find(flow => flow.service === "identity");
  const infraFlow = scenarioSnapshot(data).find(flow => flow.service === "infrastructure");
  ui.navigate(`#flows?service=infrastructure&item=${identityFlow.id}`);
  assert.ok(!catalogIds(ui).includes(identityFlow.id));
  const selectedHeading = visibleText(detailMarkup(ui).match(/<h2>([\s\S]*?)<\/h2>/)?.[1] || "");
  assert.equal(selectedHeading, infraFlow.title);

  const outsideEvent = data.events.find(event => event.producer !== "notification" && !event.consumers.includes("notification"));
  ui.navigate(`#events?service=notification&item=${encodeURIComponent(outsideEvent.type)}&plan=1`);
  assert.ok(!catalogIds(ui).includes(outsideEvent.type));
  assert.ok(!visibleText(detailMarkup(ui)).includes(outsideEvent.type));
});

test("service filters discover new owners from data and do not duplicate a self-consumed event", () => {
  const data = dataSnapshot();
  const id = "test_new_service";
  data.services.push({ id, name: "Test new service", status: "implemented" });
  const operation = { ...data.operations[0], id: "testNewOperation", service: id };
  data.operations.push(operation);
  const flow = { ...data.details[0].flows[0], id: "test-new-flow", title: "Test new flow", operationIds: [operation.id] };
  data.details.push({ serviceId: id, flows: [flow], facts: [], operationNotes: {} });
  const event = { ...data.events[0], type: "test.event.created", subject: "cookie.events.test.event.created.v1",
    producer: id, consumers: [id, "notification"], implementedConsumers: [id, "notification"] };
  data.events.push(event);
  const ui = harness(data);
  for (const [view, expected] of [["api", operation.id], ["events", eventId(ui, event)], ["flows", flow.id]]) {
    ui.navigate(`#${view}`);
    ui.click(`[data-action="catalog-filter"][data-service="${id}"]`);
    assert.deepEqual(catalogIds(ui), [expected]);
    assert.deepEqual(catalogGroups(ui).map(group => group.owner), [id]);
  }
  ui.navigate(`#events?service=${id}`);
  for (const direction of ["published", "consumed"]) {
    ui.click(`[data-action="event-direction"][data-direction="${direction}"]`);
    assert.deepEqual(catalogIds(ui), [eventId(ui, event)]);
  }
});

test("every operation renders readable parameters, request fields and selectable responses", async t => {
  const ui = harness();
  assert.ok(ui.data.operations.some(operation => operation.visibility === "internal"), "Include private probes");
  for (const operation of ui.data.operations) {
    await t.test(operation.id, () => {
      ui.navigate(`#api?item=${encodeURIComponent(operation.id)}`);
      const visible = visibleText(ui.markup());
      assert.ok(visible.includes(operation.path), "Route is visible");
      assert.ok(visible.includes(operation.id), "Exact operation ID is visible");
      for (const parameter of operation.parameters || []) {
        assert.ok(visible.includes(parameter.name), `Parameter ${parameter.name} is visible`);
      }
      const bodyStart = ui.markup().indexOf("<h3>Тело запроса");
      const bodyEnd = ui.markup().indexOf('<section class="detail-section"><h3>Ответы', bodyStart);
      const request = visibleText(ui.markup().slice(bodyStart, bodyEnd));
      for (const content of Object.values(operation.requestBody?.content || {})) {
        for (const field of propertyNames(content.schema)) {
          assert.ok(request.includes(field), `Request field ${field} is visible outside raw JSON`);
        }
      }
      for (const [status, response] of Object.entries(operation.responses)) {
        ui.click(`[data-action="response"][data-response="${status}"]`);
        const rendered = visibleText(ui.element("response-body").innerHTML);
        assert.ok(rendered.includes((response.description || "").replace(/\s+/g, " ").trim()),
          `Response ${status} description is visible`);
        for (const header of Object.keys(response.headers || {})) {
          assert.ok(rendered.includes(header), `Response ${status} header ${header} is visible`);
        }
        for (const content of Object.values(response.content || {})) {
          for (const field of propertyNames(content.schema)) {
            assert.ok(rendered.includes(field), `Response ${status} field ${field} is visible outside raw JSON`);
          }
        }
      }
    });
  }
});

test("turning off the plan removes the selected planned event from the catalog", () => {
  const ui = harness();
  const event = ui.data.events.find(value => value.status === "planned");
  assert.ok(event, "Fixture includes a planned producer");
  ui.navigate(`#events?item=${encodeURIComponent(eventId(ui, event))}&plan=1`);
  assert.ok(catalogIds(ui).includes(eventId(ui, event)));
  ui.togglePlan(false);
  const displayed = catalogIds(ui);
  assert.ok(!displayed.includes(eventId(ui, event)), "Selected planned event must be hidden too");
  assert.ok(displayed.every(id => ui.data.events.find(value => eventId(ui, value) === id).status === "implemented"));
});

test("plan toggle preserves an implemented consumer filter and hides its selected planned event detail", () => {
  const ui = harness();
  const event = ui.data.events.find(value => value.status === "planned" && value.consumers.includes("notification"));
  ui.navigate(`#events?service=notification&direction=consumed&item=${encodeURIComponent(eventId(ui, event))}&plan=1`);
  assert.ok(visibleText(detailMarkup(ui)).includes(event.type));
  ui.togglePlan(false);
  const params = new URLSearchParams(ui.hash().split("?")[1]);
  assert.equal(params.get("service"), "notification");
  assert.equal(params.get("direction"), "consumed");
  assert.equal(params.get("item"), null);
  assert.ok(!visibleText(detailMarkup(ui)).includes(event.type));
  assert.deepEqual(catalogIds(ui).sort(), ui.data.events.filter(value =>
    value.status === "implemented" && value.consumers.includes("notification")).map(value => eventId(ui, value)).sort());
  ui.togglePlan(true);
  assert.deepEqual(catalogIds(ui).sort(), ui.data.events.filter(value => value.consumers.includes("notification"))
    .map(value => eventId(ui, value)).sort());

  ui.click('[data-action="catalog-filter"][data-service="recipe"]');
  ui.togglePlan(false);
  assert.equal(new URLSearchParams(ui.hash().split("?")[1]).get("service"), "recipe");
  ui.togglePlan(true);
  ui.click('[data-action="catalog-filter"][data-service="shopping"]');
  ui.togglePlan(false);
  const reset = new URLSearchParams(ui.hash().split("?")[1]);
  assert.equal(reset.get("service"), null, "Hiding the plan removes a planned service filter");
  assert.equal(reset.get("direction"), null, "Direction is removed together with its service");
  assert.deepEqual(catalogIds(ui).sort(), ui.data.events.filter(value => value.status === "implemented")
    .map(value => eventId(ui, value)).sort());
});

test("toggling planned components preserves the scenario being traced", () => {
  const ui = harness();
  const flow = ui.data.details.find(value => value.serviceId === "identity").flows[0];
  ui.navigate(`#map?flow=${flow.id}`);
  for (const checked of [true, false]) {
    ui.togglePlan(checked);
    assert.equal(new URLSearchParams(ui.hash().split("?")[1]).get("flow"), flow.id);
    assert.ok(visibleText(ui.markup()).includes(flow.title));
    assert.match(ui.markup(), /data-action="next-step"/, "Scenario controls remain available");
  }
});

test("both device removal routes lead to the account-scoped deletion flow", () => {
  const ui = harness();
  const removal = scenarioSnapshot(ui.data).find(flow => flow.id === "notification-unregister-device");
  for (const id of ["unregisterDevice", "unregisterDeviceByRegistrationId"]) {
    assert.ok(removal.operationIds.includes(id));
    ui.navigate(`#api?item=${id}&service=notification`);
    assert.ok(visibleText(detailMarkup(ui)).includes(id));
    ui.click(`a[href="#map?flow=${removal.id}"]`);
    assert.match(ui.markup(), /data-node="notification_db"/);
  }
});

test("Notification continuations reach replayed deletions and water reminder decisions", () => {
  const ui = harness();
  for (const [operation, ...continuations] of [
    ["requestAccountDeletion", "identity-deletion-reconciliation", "notification-account-deletion"],
    ["addWaterEntry", "nutrition-outbox", "notification-snapshot-ingestion", "notification-reminder-delivery"],
  ]) {
    ui.navigate(`#api?item=${operation}`);
    for (const id of continuations) {
      ui.click(`a.mini-link[href="#flows?item=${id}"]`);
      assert.equal(ui.hash(), `#flows?item=${id}`);
      assert.ok(detailMarkup(ui).includes(`href="#map?flow=${id}"`));
    }
  }
});

test("push path reaches APNs through FCM and remains navigable on the map", () => {
  const ui = harness();
  const pushCalls = ui.data.calls.filter(call => call.caller === "notification"
    && ["fcm", "apns"].includes(call.callee));
  assert.deepEqual(pushCalls.map(call => call.callee), ["fcm"]);
  ui.navigate("#map?flow=notification-reminder-delivery");
  assert.match(ui.markup(), /data-edge="notification-fcm"/);
  assert.match(ui.markup(), /data-edge="fcm-apns"/);
  assert.doesNotMatch(ui.markup(), /data-edge="notification-apns"/);
  const steps = scenarioSnapshot(ui.data).find(flow => flow.id === "notification-reminder-delivery").steps;
  const fcmIndex = steps.findIndex(step => step.node === "fcm");
  assert.equal(steps[fcmIndex + 1].node, "apns");
  ui.click('[data-edge="fcm-apns"]');
  assert.ok(visibleText(ui.markup()).includes("FCM → APNs"));
});

test("opening a search result for the current URL restores its operation view", () => {
  const ui = harness();
  const operation = ui.data.operations.find(value => value.visibility !== "internal");
  const hash = `#api?item=${encodeURIComponent(operation.id)}`;
  ui.navigate(hash);
  ui.search(operation.id);
  assert.match(ui.markup(), /<h1>Поиск по архитектуре<\/h1>/);
  ui.click(`a[href="${hash}"]`);
  assert.match(ui.markup(), /<h1>HTTP-запросы<\/h1>/);
  assert.equal(ui.element("search").value, "");
});

test("schema values and embedded source text remain inert markup", () => {
  const data = dataSnapshot();
  const attack = '<img src=x onerror="globalThis.compromised=true">';
  const sourcePath = `contracts/openapi/public/quote"><svg onload=alert(1)>.yaml`;
  const operation = data.operations.find(value => value.requestBody);
  operation.summary = attack;
  operation.source = { path: sourcePath, line: 1 };
  operation.requestBody = {
    required: true,
    content: { "application/json": { schema: {
      type: "object",
      properties: { unsafeValue: { type: "string", description: attack, enum: [attack] } },
    } } },
  };
  data.sources[sourcePath] = `${attack}\n</script><script>alert(1)</script>`;
  const ui = harness(data, `#api?item=${encodeURIComponent(operation.id)}`);
  assert.ok(!ui.markup().includes(attack));
  assert.ok(!ui.markup().includes('<svg onload=alert(1)>'));
  assert.ok(visibleText(ui.markup()).includes(attack), "Escaping preserves readable schema text");
  ui.click("[data-source]");
  assert.equal(ui.element("source-dialog").open, true);
  assert.equal(ui.element("source-title").textContent, sourcePath);
  const rendered = ui.element("source-content").innerHTML;
  assert.ok(!rendered.includes("<img"));
  assert.ok(!rendered.includes("<script"));
  assert.ok(visibleText(rendered).includes(attack), "Source viewer displays escaped source, not executable tags");
});

test("User operations use their own facts and do not claim active production ingress", () => {
  const data = dataSnapshot();
  const ui = harness(data, "#api?item=getProfile&service=user");
  assert.ok(ui.markup().includes('id="fact-user-jwks"'));
  assert.ok(!ui.markup().includes('id="fact-notification-jwks-http"'));
  assert.ok(!ui.markup().includes('id="fact-infra-gateway-deadlines"'));
  assert.ok(visibleText(ui.markup()).includes("production ingress"));
});

test("event delivery names the actual implemented producer", () => {
  const ui = harness(dataSnapshot(), "#events?item=user.profile.updated&service=user");
  const delivery = visibleText(detailMarkup(ui)).split("Доставка и ошибки")[1];
  assert.ok(delivery.includes("User"));
  assert.ok(!delivery.includes("Identity"));
});

test("Nutrition map exposes local HTTP, owned storage and mounted keys without a production route", () => {
  const ui = harness(undefined, "#map?item=nutrition");
  for (const node of ["nutrition", "nutrition_db", "nutrition_jwks", "nutrition_client"])
    assert.match(ui.markup(), new RegExp(`data-node="${node}"`));
  for (const edge of ["local-nutrition", "nutrition-db", "nutrition-jwks-file", "nutrition-nats", "nats-nutrition"])
    assert.match(ui.markup(), new RegExp(`data-edge="${edge}"`));
  assert.doesNotMatch(ui.markup(), /data-edge="gateway-nutrition"/);
  ui.navigate("#api?item=createMeal");
  assert.match(visibleText(ui.markup()), /Локальный HTTP :8083/);
  assert.doesNotMatch(ui.markup().match(/<div class="flow-strip">([\s\S]*?)<\/div>/)[1], /API Gateway/);
});

test("every Nutrition operation has a navigable flow and async continuations reach implemented consumers", () => {
  const ui = harness();
  const details = ui.data.details.find(d => d.serviceId === "nutrition");
  assert.ok(details, "Nutrition requires handwritten flows, not only generated HTTP data");
  const allFlows = ui.data.details.flatMap(d => d.flows);
  for (const op of ui.data.operations.filter(o => o.service === "nutrition")) {
    const note = details.operationNotes[op.id];
    assert.ok(note, `${op.id} must link to its flow`);
    assert.ok(details.flows.find(f => f.id === note.flowId).operationIds.includes(op.id));
    ui.navigate(`#map?flow=${note.flowId}`);
    for (const step of details.flows.find(f => f.id === note.flowId).steps)
      assert.match(ui.markup(), new RegExp(`data-node="${step.node}"`));
  }
  assert.equal(details.operationNotes.addRecipeToDiary.flowId, "nutrition-eaten");
  assert.equal(details.operationNotes["nutrition:readNutritionPlanningDay"].flowId, "nutrition-planning-day");
  const link = ui.data.events.find(e => e.type === "nutrition.plan_item_fact.changed");
  assert.equal(link.subject, "cookie.events.nutrition.plan_item_fact.changed.v1");
  assert.ok(link.consumers.includes("meal_planner"));
  const outbox = details.flows.find(f => f.id === "nutrition-outbox");
  assert.ok(outbox.nextFlows.includes("notification-snapshot-ingestion"));
  assert.ok(allFlows.some(f => f.id.startsWith("identity-") && f.nextFlows?.includes("nutrition-deletion")));
  ui.navigate("#events?service=nutrition&direction=published");
  assert.deepEqual(catalogIds(ui).sort(), ui.data.events.filter(e => e.producer === "nutrition" && e.status === "implemented")
    .map(e => eventId(ui, e)).sort());
  ui.navigate("#events?service=nutrition&direction=consumed");
  assert.ok(catalogIds(ui).includes("account.deletion.requested"));
  assert.ok(catalogIds(ui).includes("progress.nutrition_cut.requested"));
  assert.ok(catalogIds(ui).includes("progress.nutrition_replay.requested"));
});

test("Progress distinguishes private workload reads from public routes and probes", () => {
  const ui = harness();
  const internal = ui.data.operations.find(op => op.originalOperationId === "getProgressTodayInternal");
  assert.equal(internal.visibility, "workload");
  assert.equal(internal.path, "/internal/v1/progress/today");
  ui.navigate(`#api?service=progress&item=${encodeURIComponent(internal.id)}`);
  assert.match(visibleText(ui.markup()), /Mobile BFF/);
  assert.match(visibleText(ui.markup()), /Закрыт на ingress/);
});

test("Nutrition probes distinguish dependency-free liveness from readiness", () => {
  const ui = harness();
  const details = ui.data.details.find(d => d.serviceId === "nutrition");
  const flowFor = id => details.flows.find(f => f.id === details.operationNotes[id].flowId);
  const live = flowFor("nutrition:getLiveness");
  const ready = flowFor("nutrition:getReadiness");
  assert.ok(live.steps.some(s => s.node === "nutrition"));
  assert.ok(!live.steps.some(s => ["nutrition_db", "nutrition_jwks"].includes(s.node)));
  for (const node of ["nutrition", "nutrition_db", "nutrition_jwks"])
    assert.ok(ready.steps.some(s => s.node === node));
});

test("Nutrition operation limits come from its own runtime, never Notification or gateway", () => {
  const ui = harness();
  for (const operation of ["createMeal", "nutrition:getReadiness", "nutrition:getLiveness"]) {
    ui.navigate(`#api?item=${encodeURIComponent(operation)}`);
    const panel = ui.markup().split('<h3>Таймауты и ограничения</h3>')[1].split('<section class="detail-section">')[0];
    assert.match(panel, /fact-nutrition-/);
    assert.doesNotMatch(panel, /fact-notification-|fact-infra-gateway-/);
  }
});

test("event versions have distinct links and preserve historical subjects", () => {
  const ui = harness(undefined, "#events?plan=1&service=user");
  const v1 = "cookie.events.user.goal.changed.v1";
  const v2 = "cookie.events.user.goal.changed.v2";
  assert.ok(catalogIds(ui).includes(v1));
  assert.ok(catalogIds(ui).includes(v2));
  ui.navigate(`#events?plan=1&service=user&item=${encodeURIComponent(v1)}`);
  assert.match(visibleText(detailMarkup(ui)), /Event version 1/);
  ui.togglePlan(false);
  assert.ok(!catalogIds(ui).includes(v1));
  assert.ok(catalogIds(ui).includes(v2));
  ui.navigate("#events?service=user&item=user.goal.changed");
  assert.match(visibleText(detailMarkup(ui)), /Event version 2/);
});

test("Health preview and account-scoped import link to owned flows", () => {
  const ui = harness();
  const health = ui.data.details.find(entry => entry.serviceId === "health");
  for (const id of ["calculateNutritionAssessment","importHealthBatch","health:getLiveness","health:getReadiness"]) {
    const flow = health.flows.find(item => item.id === health.operationNotes[id].flowId);
    assert.ok(flow.operationIds.includes(id));
    ui.navigate(`#map?flow=${flow.id}`);
    assert.match(ui.markup(), /data-node="health"/);
  }
});

test("User confirms signed Health previews immediately and only onboarding sends the first weight", () => {
  const ui = harness();
  const flows = ui.data.details.flatMap(service => service.flows);
  const flow = id => flows.find(item => item.id === id);
  const operationFlow = id => {
    const op = ui.data.operations.find(item => item.id === id);
    const owner = ui.data.details.find(item => item.serviceId === op.service);
    const linked = flow(owner.operationNotes[id].flowId);
    assert.ok(linked.operationIds.includes(id));
    assert.ok(op.responses["200"]);
    assert.ok(!op.responses["202"]);
    return linked;
  };
  const preview = operationFlow("calculateNutritionAssessment");
  const onboarding = operationFlow("completeOnboarding");
  const recalc = operationFlow("acceptNutritionAssessment");
  for (const acceptance of [onboarding, recalc]) {
    assert.ok(preview.nextFlows.includes(acceptance.id));
    assert.ok(acceptance.steps.some(step => step.node === "user_db"));
    assert.ok(acceptance.nextFlows.includes("user-publish"));
  }
  assert.ok(!ui.data.operations.some(op => op.path.includes("/goal-attempts")));
  const weight = flow("health-execute");
  assert.ok(onboarding.nextFlows.includes(weight.id));
  assert.ok(!recalc.nextFlows.includes(weight.id));
  const event = ui.data.events.find(item => item.type === "user.initial_weight.requested");
  assert.equal(event.status, "implemented");
  assert.equal(event.producer, "user");
  assert.deepEqual(event.implementedConsumers, ["health"]);
  assert.deepEqual(event.payload, ["accountId", "receiptId", "encryptedPayload"]);
  assert.ok(!ui.data.events.some(item => item.type.includes(".goal_assessment.")));
  ui.navigate("#map?flow=" + weight.id);
  for (const id of ["user-publish", "nats-health", "health-db", "health-publish"]) {
    const edge = ui.markup().split(`data-edge="${id}"`)[1]?.split("</g>")[0];
    assert.match(edge, /class="map-edge [^"]*highlighted/);
  }
  ui.click('[data-edge="nats-health"]');
  assert.ok(visibleText(ui.markup()).includes(event.subject));
});

test("Media exposes a direct S3 path and a private Nutrition attachment call", () => {
  const ui = harness(undefined, "#map?item=media");
  for (const id of ["media_client", "media", "media_db", "media_jwks", "object_storage"])
    assert.match(ui.markup(), new RegExp(`data-node="${id}"`));
  for (const id of ["local-media", "client-s3", "media-s3", "media-db", "nutrition-media", "media-jwks", "nats-media"])
    assert.match(ui.markup(), new RegExp(`data-edge="${id}"`));
  assert.doesNotMatch(ui.markup(), /data-edge="gateway-media"/);
  ui.click('[data-edge="nutrition-media"]');
  ui.click('a[href^="#api?item=media%3AresolveMedia"]');
  const strip = ui.markup().match(/<div class="flow-strip">([\s\S]*?)<\/div>/)[1];
  assert.match(visibleText(strip), /Nutrition.*Media/);
  assert.doesNotMatch(visibleText(strip), /Mobile BFF/);
  assert.match(visibleText(detailMarkup(ui)), /Bearer <workload JWT>/);
  assert.equal(ui.data.calls.find(c => c.caller === "nutrition" && c.callee === "media").status, "implemented");
  assert.equal(ui.data.calls.find(c => c.caller === "media" && c.callee === "object_storage").status, "implemented");
  const direct = ui.data.calls.find(c => c.caller === "mobile_client" && c.callee === "object_storage");
  assert.equal(direct.status, "implemented");
  assert.match(ui.data.sources[direct.implementation_source], /class PhotoTransfers/);
  assert.equal(ui.data.calls.find(c => c.caller === "recipe" && c.callee === "media").status, "planned");
  ui.navigate("#events?service=media&direction=consumed");
  assert.deepEqual(catalogIds(ui).sort(), ["account.deletion.requested", "nutrition.media.attached"]);
  const attachment = ui.data.events.find(e => e.type === "nutrition.media.attached");
  assert.equal(attachment.subject, "cookie.events.nutrition.media.attached.v1");
  assert.equal(attachment.aggregate_type, "media_attachment");
  assert.deepEqual(attachment.payload, ["userId", "purpose", "mediaIds"]);
  assert.ok(attachment.implementedConsumers.includes("media"));
  assert.ok(ui.data.events.find(e => e.type === "account.deletion.requested").implementedConsumers.includes("media"));
});

test("Media paths connect upload, processing, retrieval and deletion to the implemented operations", () => {
  const ui = harness();
  const details = ui.data.details.find(d => d.serviceId === "media");
  const flows = ui.data.details.flatMap(d => d.flows);
  const flow = id => flows.find(f => f.id === id);
  for (const op of ui.data.operations.filter(o => o.service === "media")) {
    const note = details.operationNotes[op.id];
    assert.ok(note, op.id);
    assert.ok(flow(note.flowId).operationIds.includes(op.id));
    assert.ok(note.factIds.length && note.factIds.every(id => details.facts.some(f => f.id === id)));
    ui.navigate("#api?item=" + encodeURIComponent(op.id));
    if (op.visibility === "public") {
      const strip = ui.markup().match(/<div class="flow-strip">([\s\S]*?)<\/div>/)[1];
      assert.match(visibleText(strip), /Локальный HTTP :8087/);
      assert.doesNotMatch(visibleText(strip), /API Gateway/);
    }
    ui.navigate("#map?flow=" + note.flowId);
    for (const step of flow(note.flowId).steps) assert.match(ui.markup(), new RegExp('data-node="' + step.node + '"'));
  }
  for (const id of ["media-upload", "media-download"]) {
    assert.equal(flow(id).steps.at(-1).node, "object_storage");
  }
  assert.ok(flow("media-confirm").nextFlows.includes("media-process"));
  assert.ok(flow("nutrition-outbox").nextFlows.includes("media-attachment"));
  assert.ok(flow("nutrition-saved").nextFlows.includes("nutrition-outbox"));
  assert.ok(flows.some(f => f.id.startsWith("identity-") && f.nextFlows?.includes("media-deletion")));
  for (const id of ["media-process", "media-deletion", "media-remove"])
    assert.ok(flow(id).nextFlows.includes("media-cleanup"));
  for (const id of ["nutrition-read", "nutrition-meal", "nutrition-children", "nutrition-saved"])
    assert.ok(flow(id).steps.some(step => step.node === "media"));
  for (const node of ["media_db", "media_jwks", "nats"]) {
    assert.ok(flow("media-ready").steps.some(step => step.node === node));
    assert.ok(!flow("media-live").steps.some(step => step.node === node));
  }
});

test("Catalog exposes OFF and private stores with plans off and no recipe call", () => {
  const ui = harness(undefined, "#map?item=food_catalog");
  for (const node of ["food_catalog","catalog_db","catalog_redis","open_food_facts","catalog_gateway"])
    assert.match(ui.markup(), new RegExp(`data-node="${node}"`));
  for (const edge of ["catalog-http","catalog-postgres","catalog-keys","catalog-off","catalog-events","catalog-cache"])
    assert.match(ui.markup(), new RegExp(`data-edge="${edge}"`));
  assert.ok(!ui.data.calls.some(c => [c.caller,c.callee].includes("food_catalog") &&
    [c.caller,c.callee].some(n => ["recipe","nutrition"].includes(n))));
  assert.ok(!ui.markup().includes('data-edge="model-food_catalog:redis:'), "Catalog never uses Notification Redis");
  assert.match(ui.markup(), /class="catalog-status"/);
  assert.deepEqual(ui.data.operations.filter(o => o.service === "food_catalog" && o.status === "implemented" && o.scope !== "runtime").map(o => o.id).filter(id => !/ready|health|liveness|readiness/i.test(id)).sort(), ["getFoodByBarcode","searchFoods"]);
  const remove = ui.data.details.flatMap(d => d.flows).find(f => f.id === "identity-delete");
  assert.ok(remove.nextFlows.includes("food-catalog-deletion"));
});

test("Both Food Catalog operations display the local Caddy route", () => {
  const ui = harness();
  for (const id of ["searchFoods", "getFoodByBarcode"]) {
    ui.navigate("#api?item=" + id);
    const strip = ui.markup().match(/<div class="flow-strip">([\s\S]*?)<\/div>/)[1];
    assert.match(visibleText(strip), /Локальный Caddy :8090.*Food Catalog/);
    assert.doesNotMatch(visibleText(strip), /API Gateway/);
  }
});

test("Web BFF connects site and panel to distinct operations and stores", () => {
  const ui = harness(undefined, "#map?item=web_bff");
  for (const id of ["web-site", "web-admin", "web-site-db", "web-admin-db", "web-identity", "web-owners", "web-user", "web-erasure"])
    assert.ok(ui.markup().includes(`data-edge="${id}"`));
  const calls = ui.data.calls.filter(c=>c.caller==="web_bff");
  assert.deepEqual(calls.map(c=>[c.callee, c.status]).sort(), [["identity","implemented"], ["user","implemented"]]);
  const owners = calls.find(c=>c.callee==="identity");
  assert.equal(owners.workload_subject, "web_bff_admin");
  assert.equal(owners.user_context, "forbidden");
  ui.togglePlan(true);
  assert.doesNotMatch(ui.markup(), /data-edge="model-web_bff:/);
  ui.togglePlan(false);
  for (const route of ["web-site","web-admin"]) {
    ui.navigate("#map?item=web_gateway");
    ui.click(`[data-edge="${route}"]`);
    const included = ui.data.operations.filter(o=>o.service==="web_bff" && o.visibility==="browser");
    for (const operation of included) {
      const expected = ["both", route==="web-site" ? "site" : "admin"].includes(operation["x-browser-realm"]);
      assert.equal(ui.markup().includes("#api?item="+encodeURIComponent(operation.id)), expected, operation.id);
    }
  }
  ui.click('a[href^="#api?item=web_bff%3AloginBrowser"]');
  assert.match(visibleText(detailMarkup(ui)), /__Host-web-csrf/);
  ui.click('a[href="#flows?item=web-bff-admin"]');
  ui.click('a[href="#map?flow=web-bff-admin"]');
  assert.match(ui.markup(), /class="diagram-node web_bff_admin +" data-action/);
  assert.match(ui.markup(), /class="diagram-node web_bff_db +dimmed"/);
  ui.navigate("#api?item=web_bff%3AgetBrowserSession");
  ui.click('a[href="#flows?item=web-bff-refresh"]');
  ui.click('a[href="#map?flow=web-bff-refresh"]');
  assert.match(ui.markup(), /class="diagram-node web_bff_db +selected/);
  ui.click('[data-action="next-step"]');
  assert.match(ui.markup(), /class="diagram-node web_bff +selected/);
  for (const id of owners.provider_operations) {
    ui.navigate("#api?item=identity%3A"+id);
    const panel = visibleText(detailMarkup(ui));
    assert.match(panel, /workload JWT/);
    assert.doesNotMatch(panel, /X-Cookie-User-Token/);
  }
  ui.navigate("#map?flow=identity-owner-access");
  assert.match(ui.markup(), /class="diagram-node web_bff_admin +selected/);
});

test("Site deletion connects Identity to the site inbox without crossing into the panel", () => {
  const ui = harness(undefined, "#events?service=web_bff&direction=consumed");
  assert.deepEqual(catalogIds(ui), ["account.deletion.requested"]);
  ui.togglePlan(true);
  assert.deepEqual(catalogIds(ui), ["account.deletion.requested"]);
  ui.navigate("#events?service=web_bff&direction=published");
  assert.deepEqual(catalogIds(ui), []);
  for (const flow of ["identity-delete", "web-bff-delete"]) {
    ui.navigate("#map?flow="+flow);
    ui.click('a[href="#flows?item=web-bff-erasure"]');
    ui.click('a[href="#map?flow=web-bff-erasure"]');
    assert.match(ui.markup(), /class="diagram-node web_bff_admin +dimmed"/);
    assert.match(ui.markup(), /class="diagram-node web_bff_db +" data-action/);
    assert.match(ui.markup(), /data-edge="web-erasure"[^>]+>.*class="map-edge event highlighted"/);
  }
});

test("Browser contracts trace every operation and document each realm's credentials", () => {
  const ui = harness();
  const detail = ui.data.details.find(d=>d.serviceId==="web_bff");
  const ops = ui.data.operations.filter(o=>o.service==="web_bff");
  const byRealm = name=>ops.filter(o=>o["x-browser-realm"]===name).map(o=>o.path).sort();
  assert.deepEqual(byRealm("both"), ["/api/login", "/api/logout", "/api/session"]);
  assert.deepEqual(byRealm("admin"), ["/api/activation/confirm", "/api/activation/start"]);
  assert.equal(byRealm("site").length, 21);
  assert.deepEqual(ops.filter(o=>o.visibility!=="browser").map(o=>o.path).sort(), ["/healthz", "/readyz"]);
  for (const op of ops) {
    const note = detail.operationNotes[op.id];
    const flow = detail.flows.find(item=>item.id===note.flowId);
    assert.ok(flow.operationIds.includes(op.id));
    ui.navigate(`#api?service=web_bff&item=${encodeURIComponent(op.id)}`);
    const panel = visibleText(detailMarkup(ui));
    if (op.visibility==="browser") {
      assert.doesNotMatch(panel, /Bearer|API Gateway|Оркестратор/);
      if (op.method!=="GET") assert.match(panel, /X-CSRF-Token/);
      if (op.security.some(rule=>Object.keys(rule).length===0)) assert.match(panel, /Без авторизации/);
      else assert.match(panel, /__Host-/);
      if (op.path==="/api/deletion/status") assert.match(panel,/__Host-web-deletion/);
    } else {
      assert.doesNotMatch(panel, /__Host-/);
    }
    ui.click(`a[href="#map?flow=${flow.id}"]`);
    for (const step of flow.steps) {
      assert.ok(ui.markup().includes(`data-node="${step.node}"`));
      if (op["x-browser-realm"]==="site") assert.ok(!step.node.startsWith("web_bff_admin"));
      if (op["x-browser-realm"]==="admin") assert.ok(!["web_bff","web_bff_db","user","nats"].includes(step.node));
    }
  }
});

test("Recipe separates mobile, operator and delegated snapshot access", () => {
  const ui = harness();
  const recipe = ui.data.operations.filter(op => op.service === "recipe");
  assert.equal(recipe.filter(op => op.visibility === "public").length, 13);
  assert.ok(recipe.some(op => op.originalOperationId === "updateCookingSessionStep" && op.visibility === "public"));
  assert.equal(recipe.filter(op => op.visibility === "operator").length, 21);
  assert.ok(recipe.some(op => op.originalOperationId === "revokeRecipeVersion" && op.visibility === "operator"));
  assert.equal(ui.data.calls.find(edge => edge.caller === "nutrition" && edge.callee === "recipe").status, "implemented");
  assert.ok(!ui.data.calls.some(edge => [edge.caller, edge.callee].sort().join("/") === "food_catalog/recipe"));
  const internal = recipe.find(op => op.originalOperationId === "resolveRecipeForNutrition");
  ui.navigate("#api?service=recipe&item=" + encodeURIComponent(internal.id));
  assert.match(visibleText(ui.markup()), /X-Cookie-User-Token/);
  const publish = recipe.find(op => op.originalOperationId === "publishRecipeDrafts");
  ui.navigate("#api?service=recipe&item=" + encodeURIComponent(publish.id));
  assert.match(visibleText(ui.markup()), /mTLS \+ Basic/);
  ui.navigate("#api?service=recipe&item=listRecipes");
  assert.match(visibleText(ui.markup()), /Локальный HTTP :8088/);
  const flows = ui.data.details.find(d => d.serviceId === "recipe").flows;
  assert.equal(flows.length, 24);
  assert.ok(flows.some(flow => flow.id === "recipe-linked-start"));
  assert.equal(ui.data.calls.find(edge => edge.caller === "recipe" && edge.callee === "meal_planner").status, "implemented");
  const scheduled = recipe.find(op => op.originalOperationId === "listScheduledRecipeCandidates");
  ui.navigate("#api?service=recipe&item=" + encodeURIComponent(scheduled.id));
  assert.match(visibleText(ui.markup()), /X-Cookie-Planning-Grant/);
  assert.ok(flows.find(flow => flow.id === "recipe-cooking-step").operationIds.includes("updateCookingSessionStep"));
  for (const flow of flows) assert.ok(flow.nextFlows.length > 0);
});

test("Planner separates live operations, diary provider and future imports", () => {
  const ui = harness();
  const planner = ui.data.operations.filter(op => op.service === "meal_planner");
  const active = planner.filter(op => op.visibility === "public").map(op => op.originalOperationId).sort();
  assert.deepEqual(Array.from(active), [
    "listMealPlans", "regenerateMealPlan", "getMealPlanGenerationStatus", "setMealPlanGenerationNotification",
    "listMealPlanAlternatives", "listEmptyMealSlotAlternatives", "changeMealPlanAllocations", "undoMealPlanChange",
    "getPlanningPreferences", "updatePlanningPreferences", "previewMealPlanDayRecalculation", "confirmMealPlanDayRecalculation", "getMealPlanIngredients"
  ].sort());
  assert.equal(planner.filter(op => op.visibility === "workload").length, 6);
  assert.ok(!planner.some(op => op.originalOperationId === "addMealPlanToCart" && op.visibility === "public"));
  const calls = ui.data.calls;
  assert.equal(calls.find(edge => edge.caller === "nutrition" && edge.callee === "meal_planner").status, "provider_ready");
  for (const service of ["user", "recipe", "identity"]) {
    assert.equal(calls.find(edge => edge.caller === "meal_planner" && edge.callee === service).status, "implemented");
  }
  assert.ok(!calls.some(edge => edge.caller === "meal_planner" && ["food_catalog","media","progress"].includes(edge.callee)));
  const flows = ui.data.details.find(d => d.serviceId === "meal_planner").flows;
  assert.ok(flows.length >= 19);
  const allFlows = ui.data.details.flatMap(service => service.flows);
  const path = ["planner-activation", "planner-publication", "planner-notifications",
    "notification-meal-week", "notification-reminder-delivery"];
  for (const [index, id] of path.slice(1).entries()) {
    assert.ok(allFlows.find(flow => flow.id === path[index]).nextFlows.includes(id));
  }
  for (const flow of flows) assert.ok(flow.steps.every(step => step.source.path && step.source.line > 0));
  ui.navigate("#api?service=meal_planner&item=getMealPlanIngredients");
  assert.match(visibleText(ui.markup()), /meal-plan-ingredients/);
  assert.match(visibleText(ui.markup()), /Локальный TLS :8091/);
});
