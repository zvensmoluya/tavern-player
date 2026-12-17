import ejs from 'ejs/ejs.js';
import get from 'lodash/get.js';

// Read-only Prompt Template subset, audited against d6f520d and 49bc7ed.
function freeze(value) {
    if (value && typeof value === 'object') {
        Object.values(value).forEach(freeze);
        Object.freeze(value);
    }
    return value;
}

const clone = value => JSON.parse(JSON.stringify(value));

function variableReaders(input, readMessageVariables) {
    const { history } = input;
    const initial = freeze(clone(input.initialVariables ?? {}));
    const current = freeze(clone(input.variables));
    const variables = Object.keys(initial).length ? Object.freeze({ ...initial, ...current }) : current;
    const local = input.localEqualsVariables ? current : freeze(clone(input.localVariables ?? {}));
    // Only the selected candidate for each visible message crosses the host boundary, on demand.
    const snapshots = new Map();
    function snapshot(index) {
        if (!snapshots.has(index)) {
            const data = readMessageVariables
                ? JSON.parse(readMessageVariables(index)) : clone(history[index].variables ?? null);
            snapshots.set(index, freeze(data));
        }
        return snapshots.get(index);
    }

    function messageVariables(filter) {
        const { id, role, swipe_id } = filter;
        if (typeof filter !== 'object' || Array.isArray(filter) ||
            Object.keys(filter).some(k => !['id', 'role', 'swipe_id'].includes(k)) ||
            (id != null && !Number.isInteger(id)) || (swipe_id != null && !Number.isInteger(swipe_id)) ||
            (role != null && !['user', 'assistant', 'system', 'any'].includes(role)))
            throw new Error('Unsupported message filter');
        let index = history.length - 1;
        if (id != null) {
            index = id < 0 ? history.length + id : id;
            if (index < 0 || index >= history.length) return null;
        } else {
            while (index >= 0) {
                if ((!role || role === 'any' || role === history[index].role) && snapshot(index) != null) break;
                index--;
            }
            if (index < 0) return null;
        }
        if (swipe_id != null && swipe_id !== (history[index].swipeId ?? 0)) return null;
        return snapshot(index);
    }

    function findVariables(key, end = history.length) {
        if (!Number.isInteger(end)) throw new Error('Invalid message range');
        const stop = end < 0 ? history.length + end : Math.min(end, history.length);
        for (let i = stop - 1; i >= 0; i--) {
            const data = snapshot(i);
            if (data != null && (key == null || get(data, key) != null)) return data;
        }
        return initial;
    }

    function getvar(key, options = {}) {
        if (typeof options === 'string') options = { scope: options };
        if (!options || typeof options !== 'object' || Array.isArray(options) ||
            Object.keys(options).some(k => !['defaults', 'clone', 'scope', 'index', 'withMsg', 'noCache'].includes(k)) ||
            (options.scope != null && !['cache', 'message', 'local', 'initial'].includes(options.scope)))
            throw new Error('Unsupported getvar options');
        // An immutable generation snapshot is the freshest state available even with noCache.
        // As in the upstream getter, withMsg only applies to explicit message scope.
        const { scope, index, defaults, withMsg } = options;
        const data = scope === 'initial' ? initial : scope === 'local' ? local :
            scope === 'message' && withMsg != null ? messageVariables(withMsg) : variables;
        if (data == null) return defaults;
        const value = key == null ? data : get(data, key, index == null ? defaults : '{}');
        if (index != null) {
            const numeric = Number(index);
            return get(JSON.parse(value || '{}'), Number.isNaN(numeric) ? index : numeric, defaults);
        }
        return options.clone && value !== undefined ? clone(value) : value;
    }
    return {
        variables, getvar, findVariables,
        getMessageVar: (key, options) => getvar(key, { ...options, scope: 'message' }),
        getLocalVar: (key, options) => getvar(key, { ...options, scope: 'local' }),
    };
}

const MAX_OUTPUT = 262144;
const MAX_REFERENCES = 128;
const MAX_DEPTH = 8;

const unsafeKey = key => ['__proto__', 'prototype', 'constructor'].includes(key);
const record = value => value && typeof value === 'object' && !Array.isArray(value);

// Only JSON data crosses the boundary between template engines. Reject accessors and functions
// before serialization, including nested ones which JSON.stringify would silently drop.
function definitionData(value) {
    let budget = MAX_OUTPUT;
    function copy(item, depth) {
        budget -= typeof item === 'string' ? item.length + 1 : 1;
        if (budget < 0 || depth > 32) throw new Error('Definition data exceeds limit');
        if (item === null || typeof item === 'boolean' || typeof item === 'string' || Number.isFinite(item)) return item;
        const array = Array.isArray(item);
        if (!array && (!record(item) || ![null, Object.prototype].includes(Object.getPrototypeOf(item))))
            throw new Error('Expected JSON definition data');
        const result = array ? [] : {};
        for (const key of Object.keys(item)) {
            const property = Object.getOwnPropertyDescriptor(item, key);
            if (unsafeKey(key) || !('value' in property) || (array && key !== String(result.length)))
                throw new Error('Invalid definition property');
            budget -= key.length;
            result[key] = copy(property.value, depth + 1);
        }
        if (array && result.length !== item.length) throw new Error('Invalid definition array');
        return Object.freeze(result);
    }
    return copy(value, 0);
}

function mergeObjects(previous, value) {
    const result = { ...previous };
    for (const [key, next] of Object.entries(value)) {
        const old = previous[key];
        result[key] = record(old) && record(next) ? mergeObjects(old, next) : next;
    }
    return result;
}

/** One root template and its getwi children contribute a bounded delta for the generation. */
function sharedData(input, base, effects) {
    const inherited = definitionData(input.defines ?? {});
    const active = new Set();
    let operations = 0;
    function assertName(name) {
        if (!name || name.length > 128 || name.includes('\uE001') || unsafeKey(name) || name in base ||
            ['define', 'getwi', 'getWorldInfo', 'world_info', 'injectPrompt', 'getPromptsInjected',
                'hasPromptsInjected', 'print', 'include', 'locals', 'escapeFn', 'rethrow', '__append', '__output'].includes(name))
            throw new Error('Invalid definition name');
    }
    for (const key of Object.keys(inherited)) assertName(key);

    function define(name, value, merge = false) {
        if (++operations > MAX_REFERENCES) throw new Error('Too many shared operations');
        if (typeof name !== 'string' || name.length > 128 || typeof merge !== 'boolean')
            throw new Error('Invalid definition');
        const [root, ...path] = name.split('.');
        assertName(root);
        if (path.some(key => !key || unsafeKey(key))) throw new Error('Invalid definition path');
        const current = root in effects.defines ? effects.defines[root] : inherited[root];
        const old = path.length ? get(current, path) : current;
        let next = definitionData(value);
        if (merge && Array.isArray(old) && Array.isArray(next)) next = [...old, ...next];
        if (merge && record(old) && record(next)) next = mergeObjects(old, next);
        // Keep siblings but replace the leaf unless the caller explicitly requested a merge.
        function replace(target, index) {
            if (index === path.length) return next;
            const key = path[index];
            const object = record(target) ? target : {};
            return { ...object, [key]: replace(object[key], index + 1) };
        }
        const checked = definitionData(replace(current, 0));
        const updates = { ...effects.defines, [root]: checked };
        if (JSON.stringify(checked) === JSON.stringify(inherited[root])) delete updates[root];
        if (JSON.stringify(updates).length > MAX_OUTPUT) throw new Error('Definition data exceeds limit');
        effects.defines = updates;
        for (const env of active) Object.defineProperty(env, root,
            { value: checked, enumerable: true, configurable: true, writable: false });
        return old;
    }

    function validateOutlet(key) {
        if (!input.outletPrefix) throw new Error('Prompt injection is unavailable at this stage');
        if (typeof key !== 'string' || !key || key.length > 128 || key.includes('\uE001'))
            throw new Error('Invalid outlet key');
    }
    const known = new Set((input.injections ?? []).map(item => item.key));
    function injectPrompt(key, prompt, order = 100, sticky = 0, uid = '') {
        validateOutlet(key);
        if (++operations > MAX_REFERENCES) throw new Error('Too many shared operations');
        if (sticky !== 0) throw new Error('Sticky injections are unsupported');
        if (typeof prompt !== 'string' || prompt.length > MAX_OUTPUT || typeof uid !== 'string' || uid.length > 128 ||
            !Number.isInteger(order) || order < -2147483648 || order > 2147483647)
            throw new Error('Invalid prompt injection');
        const items = effects.injections.slice();
        const index = items.findIndex(item => item.key === key && item.uid === uid && (uid || item.prompt === prompt));
        items[index < 0 ? items.length : index] = { key, prompt, order, uid };
        if (JSON.stringify(items).length > MAX_OUTPUT) throw new Error('Injected prompts exceed limit');
        effects.injections = items;
        known.add(key);
    }
    function hasPromptsInjected(key) {
        validateOutlet(key);
        return known.has(key);
    }
    function getPromptsInjected(key, postprocess = [], outlet = true) {
        validateOutlet(key);
        if (!Array.isArray(postprocess) || postprocess.length || outlet !== true)
            throw new Error('Injection postprocessing and immediate reads are unsupported');
        return input.outletPrefix + key + '\uE001';
    }
    return {
        bind(env) {
            const locals = { ...inherited, ...effects.defines, ...env, define, injectPrompt, hasPromptsInjected, getPromptsInjected };
            active.add(locals);
            return locals;
        },
        release(env) { active.delete(env); },
    };
}

function locateEntry(entries, book, title, currentBook) {
    const primary = book || currentBook || entries[0].book;
    const pattern = title instanceof RegExp ? new RegExp(title) : null;
    function matches(entry) {
        if (!pattern) return typeof title === 'number' ? entry.uid === title : entry.title === title;
        pattern.lastIndex = 0;
        return pattern.test(entry.title);
    }
    const index = entries.findIndex(entry => entry.book === primary && matches(entry));
    // UIDs are local to a book. Only an unqualified title may search the other enabled books.
    if (index >= 0 || book || typeof title === 'number') return index;
    return entries.findIndex(entry => entry.book !== primary && matches(entry));
}

function worldInfoContext(base, readWorldInfo, readEntry, shared) {
    let entries;
    let remainingCalls = MAX_REFERENCES;
    let remainingOutput = MAX_OUTPUT;
    const isData = value => value && typeof value === 'object' && !Array.isArray(value) && !(value instanceof RegExp);

    // Each nested render has its own path and locals. Parallel siblings can read the same entry.
    function bind(params, path, info) {
        async function getwi(book, title, data = {}) {
            if (arguments.length === 1 || (arguments.length === 2 && (title === undefined || isData(title)))) {
                data = title ?? {};
                title = book;
                book = null;
            }
            if (arguments.length > 3 || (book != null && typeof book !== 'string') || !isData(data) ||
                !(typeof title === 'string' || Number.isInteger(title) || title instanceof RegExp))
                throw new Error('Unsupported getwi arguments');
            if (--remainingCalls < 0) throw new Error('Too many world info references');
            entries ??= readEntry ? JSON.parse(readEntry(-1)) : [];

            let result;
            if (!entries.length) {
                if (readEntry) return '';
                if (book || typeof title !== 'string') throw new Error('Expected a world info title');
                result = await readWorldInfo(title);
            } else {
                const index = locateEntry(entries, book, title, info?.world);
                if (index < 0) return '';
                if (path.includes(index)) throw new Error('Cyclic world info reference');
                const entry = entries[index];
                const content = readEntry(index);
                if (entry.template === true) {
                    if (path.length >= MAX_DEPTH) throw new Error('Nested world info depth exceeded');
                    const next = Object.freeze({ world: entry.book, comment: entry.title, uid: entry.uid, content });
                    const child = bind(clone({ ...params, ...data }), [...path, index], next);
                    try {
                        result = await evaluate(content, child);
                    } finally {
                        shared.release(child);
                    }
                } else {
                    result = content;
                }
            }
            remainingOutput -= result.length;
            if (remainingOutput < 0) throw new Error('World info output exceeds limit');
            return result;
        }
        return shared.bind({ ...params, ...base, world_info: info, getwi, getWorldInfo: getwi });
    }
    return bind({}, []);
}

function createContext(input, effects, readWorldInfo = () => '', readMessageVariables, readEntry) {
    const history = input.history;
    const roles = history.map(m => m.role);
    const lastUserMessageId = roles.lastIndexOf('user');
    const lastCharMessageId = roles.lastIndexOf('assistant');
    const byRole = role => history.filter(m => !role || m.role === role);
    // end=0 is Array.slice's exclusive zero, not an alias for the latest message.
    const getChatMessages = (start = history.length, end, role) => {
        if (!Number.isInteger(start) || (typeof end === 'number' && !Number.isInteger(end)))
            throw new Error('Invalid message range');
        if (start === 0) return [];
        if (end == null) return (start > 0 ? history.slice(0, start) : history.slice(start)).map(m => m.content);
        if (typeof end === 'string') {
            const messages = byRole(end);
            return (start > 0 ? messages.slice(0, start) : messages.slice(start)).map(m => m.content);
        }
        return byRole(role).slice(start, end).map(m => m.content);
    };
    const base = {
        ...variableReaders(input, readMessageVariables),
        runType: 'generate',
        generateType: input.generateType ?? 'normal',
        generateBuffer: input.generateBuffer ?? '',
        isDryRun: false,
        userName: input.userName ?? '',
        charName: input.characterName ?? '',
        assistantName: input.characterName ?? '',
        model: input.modelId ?? '',
        lastMessageId: history.length - 1,
        lastUserMessageId,
        lastCharMessageId,
        lastUserMessage: history[lastUserMessageId]?.content ?? '',
        lastCharMessage: history[lastCharMessageId]?.content ?? '',
        getChatMessages,
        getChatMessage(index, role) {
            const messages = byRole(role);
            return messages[index > -1 ? index : messages.length + index]?.content ?? '';
        },
        matchChatMessages(pattern, options = {}) {
            if (Object.keys(options).some(k => !['start', 'end', 'role', 'and'].includes(k)))
                throw new Error('Unsupported matchChatMessages options');
            const patterns = Array.isArray(pattern) ? pattern : [pattern];
            return getChatMessages(options.start ?? -2, options.end, options.role).some(text =>
                options.and ? patterns.every(p => text.match(p)) : patterns.some(p => text.match(p)));
        },
    };
    return worldInfoContext(base, readWorldInfo, readEntry, sharedData(input, base, effects));
}

export function context(input, ...callbacks) {
    return createContext(input, { injections: [], defines: {} }, ...callbacks);
}

async function evaluate(template, env) {
    const fn = ejs.compile(template, {
        client: true, async: true, outputFunctionName: 'print', compileDebug: false,
        // Prompt Template uses identity escaping for generation, unlike stock EJS HTML output.
        escape: function (value) { return value == null ? '' : String(value); },
    });
    const result = await fn(env, undefined, () => { throw new Error('EJS include is unsupported'); });
    if (result.length > MAX_OUTPUT) throw new Error('EJS output exceeds limit');
    return result;
}

export async function render(input, readWorldInfo, readMessageVariables, readEntry) {
    return evaluate(input.template, context(input, readWorldInfo, readMessageVariables, readEntry));
}

export async function renderWithEffects(input, readWorldInfo, readMessageVariables, readEntry) {
    const effects = { injections: [], defines: {} };
    const env = createContext(input, effects, readWorldInfo, readMessageVariables, readEntry);
    const text = await evaluate(input.template, env);
    return JSON.stringify({ text, ...effects });
}
