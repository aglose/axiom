const header = document.querySelector("header");
const nav = document.querySelector("#nav");
const menu = document.querySelector("#menu");
menu.hidden = false;
const closeMenu = () => menu.setAttribute("aria-expanded", "false");
menu.addEventListener("click", () => {
  menu.setAttribute("aria-expanded", menu.getAttribute("aria-expanded") !== "true");
});
document.addEventListener("click", event => {
  if (!menu.contains(event.target)) closeMenu();
});
document.addEventListener("focusin", event => {
  if (event.target !== menu && !nav.contains(event.target)) closeMenu();
});
document.addEventListener("keydown", event => {
  if (event.key === "Escape" && menu.getAttribute("aria-expanded") === "true") {
    closeMenu();
    menu.focus();
  }
});
matchMedia("(max-width: 880px)").addEventListener("change", closeMenu);

// Preserve native fragment links, keyboard navigation and back/forward history.
const sections = [...nav.querySelectorAll('a[href^="#"]')].map(link => ({
  link, section: document.querySelector(link.hash),
}));
let activeLink;
function trackSection() {
  const marker = header.offsetHeight + Math.min(140, innerHeight / 4);
  const current = sections.find(({ section }) => {
    const { top, bottom } = section.getBoundingClientRect();
    return top <= marker && bottom > marker;
  })?.link;
  header.classList.toggle("scrolled", scrollY > 12);
  if (current !== activeLink) {
    activeLink?.removeAttribute("aria-current");
    current?.setAttribute("aria-current", "location");
    activeLink = current;
  }
}
window.addEventListener("scroll", trackSection, { passive: true });
window.addEventListener("resize", trackSection);
window.addEventListener("pageshow", trackSection);
trackSection();

const copy = document.querySelector("#copy");
const command = document.querySelector(".install code");
const statusText = document.querySelector(".install span");
let dismiss;
copy.hidden = false;
copy.addEventListener("click", async () => {
  try {
    await navigator.clipboard.writeText(command.textContent);
    statusText.textContent = "Copied!";
  } catch {
    window.getSelection().selectAllChildren(command);
    statusText.textContent = "Selected for manual copy";
  }
  clearTimeout(dismiss);
  dismiss = setTimeout(() => { statusText.textContent = ""; }, 2400);
});

function bindSwitch(selector, onSelect) {
  const group = document.querySelector(selector);
  const buttons = [...group.querySelectorAll("button")];
  group.hidden = false;
  buttons.forEach((button, index) => button.addEventListener("click", () => {
    buttons.forEach(item => item.setAttribute("aria-pressed", item === button));
    onSelect(index);
  }));
}

// Paired timings in seconds from benchmarks.md, "Six merged pull requests".
const chart = document.querySelector(".chart");
const bars = [...chart.querySelectorAll("b")];
const whole = bars.map(bar => Number(bar.textContent));
const tests = [274, 13, 310, 20, 357, 68, 352, 52, 386, 28, 453, 16];
const context = document.querySelector("#context");
const wholeDescription = context.textContent;
function plot(values) {
  bars.forEach((bar, i) => {
    const time = values[i];
    bar.style.setProperty("--height", time / 6 + "%");
    bar.dataset.label = time + "s";
    bar.textContent = "";
    bar.setAttribute("role", "img");
    bar.setAttribute("aria-label", "PR " + (1 + Math.floor(i / 2)) +
      (i % 2 ? " with Axiomatic, " : " full suite, ") + time + " seconds");
  });
  chart.classList.add("ready");
}
plot(whole);
bindSwitch("#benchmarks .switch", index => {
  plot(index ? tests : whole);
  document.querySelector("#saving").textContent = index ? "81–96%" : "66–86%";
  document.querySelector("#phase").textContent = index ? "test" : "CI";
  context.textContent = index
    ? "For the same six Element X Android PRs, these times cover test selection and execution only. Compilation and export are excluded."
    : wholeDescription;
});

const outcome = document.querySelector(".outcome");
const title = outcome.querySelector("strong");
const reason = outcome.querySelector("p");
const scenarios = [
  [title.textContent, reason.textContent],
  ["Rerun PriceTest", "PR 2 changes the rate calculation that PriceTest called. The earlier pass no longer covers the merged code."],
  ["Run the full suite", "The required signed result is missing. The GitHub Action falls back to the full Gradle test tasks."],
];
bindSwitch("#queue .switch", index => {
  [title.textContent, reason.textContent] = scenarios[index];
});

// All proposals are readable in order without JavaScript.
const route = document.querySelector(".route");
const stops = [...route.querySelectorAll('[role="tab"]')];
const panels = stops.map(stop => document.getElementById(stop.getAttribute("aria-controls")));
function showStop(index) {
  route.style.setProperty("--position", (index + .5) * 100 / stops.length + "%");
  stops.forEach((stop, i) => {
    stop.setAttribute("aria-selected", i === index);
    stop.tabIndex = i === index ? 0 : -1;
    panels[i].hidden = i !== index;
  });
}
stops.forEach((stop, index) => {
  panels[index].setAttribute("role", "tabpanel");
  panels[index].setAttribute("aria-labelledby", stop.id);
  panels[index].tabIndex = 0;
  stop.addEventListener("click", () => showStop(index));
  stop.addEventListener("keydown", event => {
    const keys = {
      ArrowRight: (index + 1) % stops.length,
      ArrowLeft: (index + stops.length - 1) % stops.length,
      Home: 0,
      End: stops.length - 1,
    };
    if (!Object.hasOwn(keys, event.key)) return;
    event.preventDefault();
    const next = keys[event.key];
    showStop(next);
    stops[next].focus();
  });
});
const plan = new URLSearchParams(location.search).get("plan");
showStop(Math.max(0, stops.findIndex(stop => stop.id === "stop-" + plan)));
route.hidden = false;
