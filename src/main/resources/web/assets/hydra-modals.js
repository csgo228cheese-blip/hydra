/*
 * Creating a server and deleting one, in the interface's own dialogs.
 *
 * Pterodactyl's client area has no screen for either - in their design both are the hosting administrator's
 * job, done from a server-rendered administration area we do not ship - so the two dialogs live here. Their
 * *look* does not: every element below is the markup their own components render, with their own class names,
 * so a dialog of ours is the same dialog as the one behind "Reinstall Server" and not a look-alike.
 *
 * Where each piece comes from (all of it checked against the stylesheets the panel ships, not assumed):
 *
 *   dialog      components/elements/dialog/Dialog.tsx + DialogFooter.tsx + style.module.css
 *               the `style-module_*` names are that module's compiled classes in this build
 *   buttons     components/elements/button - Button.Text for Cancel, Button.Danger for the destructive one,
 *               Button (primary) for the other, exactly as their own dialogs pair them
 *   input       components/elements/inputs (Input.Text) - `form-input` plus the module's own class
 *   checkbox    components/elements/Input (the only checkbox the client area renders)
 *   labels      components/elements/Label
 *   alerts      components/elements/alert/Alert
 *   spinner     components/elements/Spinner, for the button that is working
 *
 * The one thing that is not a class is the select's arrow: their Select component draws it in its own CSS
 * rather than in a utility class, so those declarations are copied verbatim from Select.tsx.
 */
(function () {
    'use strict';

    var API = '/api/client/servers';

    /** Their compiled class names, as the panel's own stylesheets define them. */
    var C = {
        backdrop: 'fixed inset-0 bg-gray-900/50 z-40',
        scroller: 'fixed inset-0 overflow-y-auto z-50',
        container: 'style-module_suvjioDE',
        panel: 'style-module_roOGoeRb',
        content: 'flex p-6 pb-0 overflow-y-auto',
        column: 'flex-1 max-h-[70vh] min-w-0',
        titleRow: 'flex items-center',
        title: 'style-module_Lib9Jbcw',
        spacer: 'invisible h-6',
        footer: 'px-6 py-3 bg-gray-700 flex items-center justify-end space-x-3 rounded-b',
        closeBox: 'absolute right-0 top-0 m-4',
        closeIcon: 'style-module_L2YCke5n',
        button: 'style-module_tpzh9TL4 style-module_G19Z2bxH',
        text: 'style-module_ATwWHiM7',
        danger: 'style-module_TENjnzzX',
        small: 'style-module_JOR3dDvS',
        square: 'style-module_LtOQWOo2',
        input: 'form-input styles-module_TkuF28YG',
        // Literally their checkbox: the class list their Input component renders, read from the file manager.
        checkbox: 'Input-sc-19rce1w-0 lbwZzj',
        label: 'block text-xs uppercase text-neutral-200 mb-1',
        help: 'text-sm text-neutral-400 mt-1',
        row: 'grid grid-cols-2 gap-4',
        block: 'mt-6',
        select: 'shadow-none block p-3 pr-8 rounded border w-full text-sm transition-colors duration-150 '
            + 'ease-linear bg-neutral-600 border-neutral-500 text-neutral-200',
        alert: 'flex items-center border-l-8 text-gray-50 rounded-md shadow px-4 py-3',
        alertDanger: 'border-red-500 bg-red-500/25',
        alertWarning: 'border-yellow-500 bg-yellow-500/25',
        alertIcon: 'w-6 h-6 mr-2',
        alertIconDanger: 'text-red-400',
        alertIconWarning: 'text-yellow-500'
    };

    /** Their Select component's own declarations, verbatim: the caret and the resets around it. */
    var SELECT_CARET = 'appearance:none;-webkit-appearance:none;-moz-appearance:none;'
        + 'background-size:1rem;background-repeat:no-repeat;'
        + 'background-position-x:calc(100% - 0.75rem);background-position-y:center;'
        + "background-image:url(\"data:image/svg+xml;charset=UTF-8,%3csvg xmlns='http://www.w3.org/2000/svg'"
        + " viewBox='0 0 20 20'%3e%3cpath fill='%23C3D1DF' d='M9.293 12.95l.707.707L15.657 8l-1.414-1.414L10"
        + " 10.828 5.757 6.586 4.343 8z'/%3e%3c/svg%3e \")";

    /** Heroicons as their bundle draws them: viewBox 24, stroked, rounded. */
    var ICON_ATTRIBUTES = {
        xmlns: 'http://www.w3.org/2000/svg',
        fill: 'none',
        viewBox: '0 0 24 24',
        'stroke-width': '2',
        stroke: 'currentColor',
        'aria-hidden': 'true'
    };
    var ICON_DANGER = 'M20.618 5.984A11.955 11.955 0 0112 2.944a11.955 11.955 0 01-8.618 3.04A12.02'
        + ' 12.02 0 003 9c0 5.591 3.824 10.29 9 11.622 5.176-1.332 9-6.03 9-11.622 0-1.042-.133-2.052-.382-3.016z'
        + 'M12 9v2m0 4h.01';
    var ICON_WARNING = 'M12 9v2m0 4h.01m-6.938 4h13.856c1.54 0 2.502-1.667 1.732-3L13.732 4c-.77-1.333-2.694'
        + '-1.333-3.464 0L3.34 16c-.77 1.333.192 3 1.732 3z';
    var ICON_CLOSE = 'M4.293 4.293a1 1 0 011.414 0L10 8.586l4.293-4.293a1 1 0 111.414 1.414L11.414 10l4.293'
        + ' 4.293a1 1 0 01-1.414 1.414L10 11.414l-4.293 4.293a1 1 0 01-1.414-1.414L8.586 10 4.293 5.707a1 1 0 010'
        + '-1.414z';

    var sequence = 0;

    // ------------------------------------------------------------------ small helpers

    function admin() {
        return !!(window.PterodactylUser && window.PterodactylUser.root_admin);
    }

    function element(tag, className, text) {
        var node = document.createElement(tag);
        if (className) {
            node.className = className;
        }
        if (text !== undefined && text !== null) {
            node.textContent = text;
        }
        return node;
    }

    function icon(paths, className) {
        var svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
        Object.keys(ICON_ATTRIBUTES).forEach(function (name) {
            svg.setAttribute(name, ICON_ATTRIBUTES[name]);
        });
        if (className) {
            svg.setAttribute('class', className);
        }
        (Array.isArray(paths) ? paths : [paths]).forEach(function (d) {
            var path = document.createElementNS('http://www.w3.org/2000/svg', 'path');
            path.setAttribute('stroke-linecap', 'round');
            path.setAttribute('stroke-linejoin', 'round');
            path.setAttribute('d', d);
            svg.appendChild(path);
        });
        return svg;
    }

    function csrf() {
        var match = document.cookie.match(/(?:^|; )XSRF-TOKEN=([^;]*)/);
        return match ? decodeURIComponent(match[1]) : '';
    }

    /** What the API said, or their wording for "that request failed". */
    function detailOf(payload, fallback) {
        var first = payload && payload.errors && payload.errors[0];
        var detail = first && (first.detail || first.title);
        return detail || fallback;
    }

    // ------------------------------------------------------------------ the dialog itself

    /**
     * Their dialog, element for element: a dimmed page, a scroller, a centred panel, a title, room for
     * anything the caller puts in, a footer with the buttons on the right, and their close button.
     */
    function dialog(titleText) {
        var id = ++sequence;
        var root = element('div');
        root.setAttribute('role', 'dialog');
        root.setAttribute('aria-modal', 'true');
        root.setAttribute('aria-labelledby', 'hydra-dialog-title-' + id);

        var backdrop = element('div', C.backdrop);
        var scroller = element('div', C.scroller);
        var container = element('div', C.container);
        var panel = element('div', C.panel);
        // Their dialog opens with framer-motion: the dimmed page fades in and the panel scales up from 0.75,
        // both over 150ms (Dialog.tsx, variants open/closed). A transition is a transition, so that is what
        // this is, at their duration and with their shape of easing.
        backdrop.style.opacity = '0';
        backdrop.style.transition = 'opacity 150ms ease-out';
        panel.style.opacity = '0';
        panel.style.transform = 'scale(0.75)';
        panel.style.transition = 'opacity 150ms ease-out, transform 150ms ease-out';
        var content = element('div', C.content);
        var column = element('div', C.column);
        content.style.overscrollBehavior = 'contain';
        var titleBox = element('div');

        var heading = element('h2', C.title, titleText);
        heading.id = 'hydra-dialog-title-' + id;
        titleBox.appendChild(heading);
        var titleRow = element('div', C.titleRow);
        titleRow.appendChild(titleBox);
        column.appendChild(titleRow);

        var body = element('div');
        column.appendChild(body);
        column.appendChild(element('div', C.spacer));
        content.appendChild(column);
        panel.appendChild(content);

        var footer = element('div', C.footer);
        panel.appendChild(footer);

        var closeButton = element('button', C.button + ' ' + C.text + ' ' + C.small + ' ' + C.square);
        closeButton.type = 'button';
        closeButton.setAttribute('aria-label', 'Close');
        closeButton.appendChild(icon(ICON_CLOSE, C.closeIcon));
        var closeBox = element('div', C.closeBox);
        closeBox.appendChild(closeButton);
        panel.appendChild(closeBox);

        container.appendChild(panel);
        scroller.appendChild(container);
        root.appendChild(backdrop);
        root.appendChild(scroller);

        var previousFocus = document.activeElement;
        var closed = false;
        var dismiss = function () {
            if (closed) {
                return;
            }
            closed = true;
            document.removeEventListener('keydown', onKey, true);
            backdrop.style.transition = 'opacity 150ms ease-in';
            panel.style.transition = 'opacity 150ms ease-in, transform 150ms ease-in';
            backdrop.style.opacity = '0';
            panel.style.opacity = '0';
            panel.style.transform = 'scale(0.75)';
            window.setTimeout(function () {
                root.remove();
            }, 160);
            if (previousFocus && previousFocus.focus) {
                previousFocus.focus();
            }
        };
        var onKey = function (event) {
            if (event.key === 'Escape' && panel.querySelector('[aria-expanded="true"]')) {
                return; // Let the open picker handle Escape first.
            }
            if (event.key === 'Escape') {
                event.preventDefault();
                dismiss();
                return;
            }
            if (event.key !== 'Tab') {
                return;
            }
            // Their dialog keeps the keyboard inside itself; so does this one.
            var focusable = panel.querySelectorAll('a[href], button:not([disabled]), input:not([disabled]),'
                + ' select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])');
            if (!focusable.length) {
                return;
            }
            var first = focusable[0];
            var last = focusable[focusable.length - 1];
            if (event.shiftKey && (document.activeElement === first || !panel.contains(document.activeElement))) {
                event.preventDefault();
                last.focus();
            } else if (!event.shiftKey && document.activeElement === last) {
                event.preventDefault();
                first.focus();
            }
        };
        document.addEventListener('keydown', onKey, true);

        // A click that starts and ends on the dimmed part closes it; one that ends on the panel does not.
        var pressedOutside = false;
        container.addEventListener('mousedown', function (event) {
            pressedOutside = event.target === container;
        });
        container.addEventListener('mouseup', function (event) {
            if (pressedOutside && event.target === container) {
                dismiss();
            }
            pressedOutside = false;
        });
        closeButton.addEventListener('click', function () {
            dismiss();
        });

        (document.getElementById('modal-portal') || document.body).appendChild(root);
        requestAnimationFrame(function () {
            backdrop.style.opacity = '1';
            panel.style.opacity = '1';
            panel.style.transform = 'scale(1)';
        });

        return {
            panel: panel,
            body: body,
            pinTitle: function () {
                titleRow.style.padding = '1.25rem 4rem 0 1.5rem';
                panel.insertBefore(titleRow, content);
                content.style.paddingTop = '0';
                column.style.maxHeight = 'min(70vh, calc(100dvh - 9rem))';
            },
            footer: footer,
            close: dismiss,
            /** One of their buttons, in the variant the caller asks for. */
            addButton: function (label, variant, onClick, disabled) {
                var button = element('button', C.button + (variant ? ' ' + variant : ''));
                button.type = 'button';
                button.textContent = label;
                button.disabled = !!disabled;
                button.addEventListener('click', function () {
                    onClick(button);
                });
                footer.appendChild(button);
                return button;
            }
        };
    }

    // ------------------------------------------------------------------ deleting a server

    /**
     * @param options {id, after} - {@code after} is where a successful delete lands; the default is the
     *                server list, because the screen that asked the question now describes nothing.
     *
     * <p>The name is read here rather than handed in by whoever opened the dialog. Renaming a server happens
     * on the same screen that offers to delete it, and a dialog that demands the name from before the rename
     * is a dialog nobody can satisfy.
     */
    function deleteServer(options) {
        if (!admin()) {
            return;
        }
        fetch(API + '/' + encodeURIComponent(options.id), { headers: { 'Accept': 'application/json' } })
            .then(function (response) {
                return response.ok ? response.json() : null;
            })
            .then(function (body) {
                var name = body && body.attributes ? body.attributes.name : '';
                if (!name) {
                    throw new Error('this server could not be read');
                }
                askToDelete(options, name);
            })
            .catch(function (failure) {
                var view = dialog('Delete server');
                view.body.appendChild(element('p', 'text-sm text-neutral-300 mt-3',
                    'The server could not be read, so there is nothing to confirm: ' + failure.message));
                view.addButton('Close', null, function () { view.close(); });
            });
    }

    function askToDelete(options, name) {
        var view = dialog('Delete ' + name);
        var explain = element('p', '', 'This stops the server, deletes its folder and everything in it, removes'
            + ' its schedules and everyone\'s access, and forgets it. There is no undo.');
        view.body.appendChild(explain);

        var backupsLabel = element('label', 'flex items-center mt-6 text-sm text-neutral-200 cursor-pointer select-none');
        backupsLabel.style.display = 'none';
        var backups = element('input', C.checkbox + ' mr-2');
        backups.type = 'checkbox';
        var backupsText = element('span');
        backupsLabel.appendChild(backups);
        backupsLabel.appendChild(backupsText);
        view.body.appendChild(backupsLabel);

        // The name is shown, not transformed: the label used to uppercase it, which made "ATM10 To The Sky"
        // and "ATM10 TO THE SKY" look identical while the check below demands an exact match. It is drawn in
        // a monospace face so the one string the operator has to reproduce is unmistakable.
        var label = element('label', 'block text-xs text-neutral-400 mt-6 mb-1',
            'Type this server\'s name to confirm');
        label.setAttribute('for', 'hydra-confirm-name');
        view.body.appendChild(label);
        view.body.appendChild(element('div', 'font-mono text-sm text-gray-100 break-all', name));
        var input = element('input', C.input + ' mt-3');
        input.id = 'hydra-confirm-name';
        input.autocomplete = 'off';
        view.body.appendChild(input);

        // The count is asked for rather than handed in, so the card, the servers screen and the disk can
        // never disagree about what is about to be deleted.
        fetch(API + '/' + encodeURIComponent(options.id) + '/backups', {
            headers: { 'Accept': 'application/json' }
        }).then(function (response) {
            return response.ok ? response.json() : null;
        }).then(function (body) {
            var list = (body && body.data) || [];
            if (!list.length) {
                return;
            }
            var bytes = 0;
            list.forEach(function (entry) {
                bytes += ((entry.attributes || {}).bytes) || 0;
            });
            backupsText.textContent = 'Delete its ' + list.length + ' backup' + (list.length === 1 ? '' : 's')
                + ' as well' + (bytes ? ' (' + human(bytes) + ')' : '') + '. Otherwise they are kept.';
            backupsLabel.style.display = 'flex';
        }).catch(function () { /* no list, no choice: the backups stay, which is the safe default */ });

        // Their dialogs put Cancel first and the action second; the action button's own class list carries
        // the hover, the focus ring and the disabled colour, so nothing here fakes a disabled look.
        view.addButton('Cancel', C.text, function () { view.close(); });
        var go = view.addButton('Delete Server', C.danger, function (button) {
            button.disabled = true;
            var url = API + '/' + encodeURIComponent(options.id)
                + (backups.checked ? '?delete_backups=1' : '');
            fetch(url, { method: 'DELETE', headers: { 'X-XSRF-TOKEN': csrf() } })
                .then(function (response) {
                    if (response.ok || response.status === 404) {
                        window.location.href = options.after || '/';
                        return null;
                    }
                    return showError(response).then(function (message) {
                        throw new Error(message);
                    });
                })
                .catch(function (failure) {
                    view.body.appendChild(notice('danger', failure.message));
                    button.disabled = false;
                });
        }, true);

        input.addEventListener('input', function () {
            go.disabled = input.value !== name;
        });
        input.addEventListener('keydown', function (event) {
            if (event.key === 'Enter' && !go.disabled) {
                go.click();
            }
        });
        input.focus();
    }

    // ------------------------------------------------------------------ creating a server

    function select() {
        var node = element('select', C.select);
        node.setAttribute('style', SELECT_CARET);
        return node;
    }

    function option(value, label) {
        var node = element('option', '', label);
        node.value = value;
        return node;
    }

    /**
     * A version list that stays inside the window, and answers like a select.
     *
     * <p>A native select draws its own popup, so a hundred Minecraft versions become a popup taller than the screen
     * whose last entries cannot be reached. This is the same list in a box of ours: a bounded height, its own
     * scrollbar, and a filter, because the version somebody wants is rarely the first one. The element in `input`
     * carries the choice, so a caller reads `input.value` exactly as it read a select's.
     */
    function boundedPicker(id) {
        var input = element('input');
        input.type = 'hidden';
        input.id = id;
        var wrapper = element('div', 'relative');
        var button = element('button', C.select + ' text-left');
        button.type = 'button';
        button.setAttribute('style', SELECT_CARET + 'cursor:pointer');
        button.id = id + '-button';
        button.setAttribute('aria-expanded', 'false');
        button.setAttribute('aria-controls', id + '-options');
        var panel = element('div', 'mt-1 w-full rounded shadow');
        panel.id = id + '-options';
        panel.setAttribute('style', 'background:#374151;border:1px solid #4b5563');
        panel.style.display = 'none';
        var filter = element('input', C.input);
        filter.placeholder = 'Filter versions';
        filter.setAttribute('aria-label', filter.placeholder);
        filter.setAttribute('style', 'margin:6px;width:calc(100% - 12px)');
        var list = element('div');
        list.style.cssText = 'max-height:min(12rem,30vh);overflow-y:auto;overscroll-behavior:contain';
        panel.appendChild(filter);
        panel.appendChild(list);
        wrapper.appendChild(button);
        wrapper.appendChild(panel);
        wrapper.appendChild(input);
        var items = [];
        var onChange = null;
        var close = function () {
            panel.style.display = 'none';
            button.setAttribute('aria-expanded', 'false');
        };
        wrapper.addEventListener('focusout', function (event) {
            if (event.relatedTarget && !wrapper.contains(event.relatedTarget)) {
                close();
            }
        });
        wrapper.addEventListener('keydown', function (event) {
            if (event.key === 'Escape' && panel.style.display !== 'none') {
                event.preventDefault();
                close();
                button.focus();
            }
        });
        var choose = function (value) {
            input.value = value;
            button.textContent = value;
            close();
            button.focus();
            if (onChange) {
                onChange();
            }
        };
        var paint = function () {
            var needle = filter.value.trim().toLowerCase();
            list.innerHTML = '';
            items.filter(function (value) {
                return !needle || value.toLowerCase().indexOf(needle) >= 0;
            }).forEach(function (value) {
                var row = element('button', 'block w-full text-left px-3 py-2 text-sm');
                row.type = 'button';
                row.textContent = value;
                if (value === input.value) {
                    row.setAttribute('style', 'background:#4b5563');
                }
                row.addEventListener('click', function () {
                    choose(value);
                });
                list.appendChild(row);
            });
            if (!list.childElementCount) {
                list.appendChild(element('p', 'px-3 py-2 text-sm', 'No matching versions'));
            }
            list.scrollTop = 0;
        };
        button.addEventListener('click', function (event) {
            event.preventDefault();
            var open = panel.style.display !== 'none';
            panel.style.display = open ? 'none' : 'block';
            button.setAttribute('aria-expanded', String(!open));
            if (!open) {
                filter.value = '';
                paint();
                panel.scrollIntoView({ block: 'nearest' });
                filter.focus({ preventScroll: true });
            }
        });
        filter.addEventListener('input', paint);
        filter.addEventListener('keydown', function (event) {
            var first = list.querySelector('button');
            if (first && event.key === 'Enter') {
                event.preventDefault();
                first.click();
            } else if (first && event.key === 'ArrowDown') {
                first.focus();
            }
        });
        return {
            input: input,
            element: wrapper,
            close: close,
            /** Clears the choice while another list is on its way, so the old core's version is never submitted. */
            reset: function (label) {
                items = [];
                onChange = null;
                input.value = '';
                button.textContent = label;
                button.disabled = true;
                close();
            },
            render: function (values, preferred, changed) {
                items = values.slice();
                onChange = changed;
                button.disabled = false;
                input.value = items.indexOf(preferred) >= 0 ? preferred : items[0];
                button.textContent = input.value;
                if (onChange) {
                    onChange();
                }
            }
        };
    }

    function newServer() {
        if (!admin() || document.getElementById('hydra-provider')) {
            return;
        }
        var view = dialog('Create Server');
        view.pinTitle();
        var identity = element('div', C.row);
        identity.style.gridTemplateColumns = 'repeat(auto-fit, minmax(min(100%, 13rem), 1fr))';
        var nameBox = element('div');
        var idBox = element('div');
        identity.appendChild(nameBox);
        identity.appendChild(idBox);
        view.body.appendChild(identity);
        var nameLabel = element('label', C.label + ' mt-6', 'Name');
        nameLabel.setAttribute('for', 'hydra-name');
        nameBox.appendChild(nameLabel);
        var name = element('input', C.input);
        name.id = 'hydra-name';
        name.placeholder = 'Survival';
        name.autocomplete = 'off';
        nameBox.appendChild(name);

        var idLabel = element('label', C.label + ' mt-6', 'Identifier (the folder name)');
        idLabel.setAttribute('for', 'hydra-id');
        idBox.appendChild(idLabel);
        var identifier = element('input', C.input);
        identifier.id = 'hydra-id';
        identifier.placeholder = 'survival';
        identifier.required = true;
        identifier.maxLength = 36;
        identifier.pattern = '[a-z0-9][a-z0-9_\\-]{0,35}';
        identifier.title = 'Use lowercase letters, digits, hyphens and underscores. Start with a letter or digit.';
        var customId = false;
        var cyrillic = 'абвгдеёжзийклмнопрстуфхцчшщъыьэюя';
        var latin = 'a b v g d e yo zh z i y k l m n o p r s t u f kh ts ch sh shch - y - e yu ya'.split(' ');
        identifier.addEventListener('input', function () { customId = !!identifier.value; });
        name.addEventListener('input', function () {
            if (!customId) {
                identifier.value = name.value.toLowerCase().replace(/[а-яё]/g, function (letter) {
                    return latin[cyrillic.indexOf(letter)];
                }).replace(/[^a-z0-9_-]+/g, '-')
                    .replace(/^[-_]+|-+$/g, '').slice(0, identifier.maxLength);
            }
        });
        identifier.autocomplete = 'off';
        idBox.appendChild(identifier);

        // A core, or a modpack that brings its own loader and Minecraft version.
        var modeLabel = element('label', C.label + ' mt-6', 'What is being installed');
        modeLabel.setAttribute('for', 'hydra-mode');
        view.body.appendChild(modeLabel);
        var mode = select();
        mode.id = 'hydra-mode';
        mode.appendChild(option('core', 'A server core I pick'));
        mode.appendChild(option('modpack', 'A modpack'));
        view.body.appendChild(mode);

        var core = element('div');
        var providerLabel = element('label', C.label + ' mt-6', 'Software');
        providerLabel.htmlFor = 'hydra-provider';
        core.appendChild(providerLabel);
        var provider = select();
        provider.id = 'hydra-provider';
        core.appendChild(provider);
        var providerNote = element('p', 'text-sm text-neutral-200 mt-1');
        core.appendChild(providerNote);
        var versionLabel = element('label', C.label + ' mt-6', 'Minecraft version');
        versionLabel.htmlFor = 'hydra-version-button';
        core.appendChild(versionLabel);
        var picker = boundedPicker('hydra-version');
        picker.reset('Loading versions...');
        var version = picker.input;
        core.appendChild(picker.element);
        var buildNote = element('p', 'text-sm text-neutral-200 mt-1', '');
        buildNote.setAttribute('role', 'status');
        buildNote.style.overflowWrap = 'anywhere';
        core.appendChild(buildNote);
        var retry = element('button', C.button + ' ' + C.small + ' mt-1', 'Retry');
        retry.type = 'button';
        retry.style.display = 'none';
        core.appendChild(retry);
        view.body.appendChild(core);

        var pack = element('div');
        pack.style.display = 'none';
        var packSourceLabel = element('label', C.label + ' mt-6', 'Where the pack comes from');
        packSourceLabel.setAttribute('for', 'hydra-pack-source');
        pack.appendChild(packSourceLabel);
        var packSource = select();
        packSource.id = 'hydra-pack-source';
        packSource.appendChild(option('modrinth', 'Modrinth'));
        packSource.appendChild(option('curseforge', 'CurseForge'));
        pack.appendChild(packSource);

        var packQueryLabel = element('label', C.label + ' mt-6', 'Search for a modpack');
        packQueryLabel.setAttribute('for', 'hydra-pack-query');
        pack.appendChild(packQueryLabel);
        var queryRow = element('div', 'flex items-center space-x-3');
        var packQuery = element('input', C.input);
        packQuery.id = 'hydra-pack-query';
        packQuery.placeholder = 'all the mods';
        var find = element('button', C.button + ' ' + C.text + ' ' + C.small);
        find.type = 'button';
        find.textContent = 'Search';
        queryRow.appendChild(packQuery);
        queryRow.appendChild(find);
        pack.appendChild(queryRow);

        var packResultsLabel = element('label', C.label + ' mt-6', 'Modpack');
        packResultsLabel.setAttribute('for', 'hydra-pack-results');
        pack.appendChild(packResultsLabel);
        var results = select();
        results.id = 'hydra-pack-results';
        results.size = 6;
        pack.appendChild(results);

        var packVersionLabel = element('label', C.label + ' mt-6', 'Version');
        packVersionLabel.setAttribute('for', 'hydra-pack-versions');
        pack.appendChild(packVersionLabel);
        var packVersions = select();
        packVersions.id = 'hydra-pack-versions';
        pack.appendChild(packVersions);

        var plan = element('p', 'text-sm text-neutral-200 mt-1');
        plan.style.display = 'none';
        plan.style.overflowWrap = 'anywhere';
        pack.appendChild(plan);
        var retryPack = element('button', C.button + ' ' + C.small + ' mt-1', 'Retry');
        retryPack.type = 'button';
        retryPack.style.display = 'none';
        pack.appendChild(retryPack);
        var warning = element('div', 'mt-4');
        warning.style.display = 'none';
        pack.appendChild(warning);
        view.body.appendChild(pack);

        var limits = element('div', C.row + ' mt-6');
        limits.style.alignItems = 'end';
        var memoryBox = element('div');
        var memoryLabel = element('label', C.label, 'Memory (MB)');
        memoryLabel.setAttribute('for', 'hydra-memory');
        memoryBox.appendChild(memoryLabel);
        var memory = element('input', C.input);
        memory.id = 'hydra-memory';
        memory.type = 'number';
        memory.min = 128;
        memory.required = true;
        memory.value = 2048;
        memoryBox.appendChild(memory);
        var cpusBox = element('div');
        var cpusLabel = element('label', C.label, 'CPU cores');
        cpusLabel.setAttribute('for', 'hydra-cpus');
        cpusBox.appendChild(cpusLabel);
        var cpus = element('input', C.input);
        cpus.id = 'hydra-cpus';
        cpus.type = 'number';
        cpus.min = 1;
        cpus.max = 256;
        cpus.required = true;
        cpus.value = 2;
        cpusBox.appendChild(cpus);
        limits.appendChild(memoryBox);
        limits.appendChild(cpusBox);
        view.body.appendChild(limits);

        var diskBox = element('div');
        var portBox = element('div');
        limits.appendChild(diskBox);
        limits.appendChild(portBox);
        var diskLabel = element('label', C.label, 'Disk (MB, 0 = unlimited)');
        diskLabel.setAttribute('for', 'hydra-disk');
        diskBox.appendChild(diskLabel);
        var disk = element('input', C.input);
        disk.id = 'hydra-disk';
        disk.type = 'number';
        disk.min = 0;
        disk.max = 2097152;
        disk.required = true;
        disk.value = 0;
        diskBox.appendChild(disk);

        var portLabel = element('label', C.label, 'Port (optional)');
        portLabel.setAttribute('for', 'hydra-port');
        portBox.appendChild(portLabel);
        var port = element('input', C.input);
        port.id = 'hydra-port';
        port.type = 'number';
        port.min = 1;
        port.max = 65535;
        port.placeholder = 'auto';
        portBox.appendChild(port);

        var choice = null;
        var coreRequest = 0;
        var packRequest = 0;
        var coreReady = false;
        var saving = false;
        var manualPort = '';
        var errors = element('div');
        errors.setAttribute('role', 'alert');
        view.body.appendChild(errors);

        function fail(failure) {
            errors.replaceChildren(notice('danger', failure.message));
            errors.scrollIntoView({ block: 'nearest' });
        }

        function updateAction() {
            create.disabled = saving || (mode.value === 'modpack' ? !choice : !coreReady);
        }

        function updatePort() {
            var selected = provider.selectedOptions[0];
            var fixed = mode.value === 'core' && selected && selected.dataset.port;
            if (!port.disabled) {
                manualPort = port.value;
            }
            port.disabled = !!fixed;
            port.value = fixed || manualPort;
            portLabel.textContent = fixed ? 'Public port (proxy)' : 'Port (optional)';
        }

        async function request(url, data) {
            var options = { credentials: 'same-origin' };
            if (data) {
                options.method = 'POST';
                options.headers = { 'Content-Type': 'application/json', 'X-XSRF-TOKEN': csrf() };
                options.body = JSON.stringify(data);
            }
            var response = await fetch(url, options);
            if (!response.ok) {
                throw new Error(await showError(response));
            }
            return response.json();
        }

        function coreStatus(message, again) {
            buildNote.textContent = message;
            retry.style.display = again ? '' : 'none';
            retry.onclick = again || null;
            updateAction();
        }

        async function previewBuild() {
            var ticket = ++coreRequest;
            var asked = provider.value;
            var wanted = version.value;
            coreReady = false;
            coreStatus('Checking build...');
            try {
                var info = await request('/api/client/software/' + encodeURIComponent(asked)
                    + '/versions/' + encodeURIComponent(wanted));
                if (ticket !== coreRequest) {
                    return;
                }
                coreReady = true;
                var details = info.build ? 'Build ' + info.build + ' · ' : '';
                coreStatus(details + 'Java ' + info.minimum_java
                    + (info.stable_build === false ? ' · Experimental build' : ''));
            } catch (failure) {
                if (ticket === coreRequest) {
                    coreStatus(failure.message, previewBuild);
                }
            }
        }

        async function fillVersions() {
            var ticket = ++coreRequest;
            var asked = provider.value;
            var selected = provider.selectedOptions[0];
            var custom = asked === 'custom';
            coreReady = custom;
            errors.replaceChildren();
            updatePort();
            providerNote.textContent = selected.title;
            picker.reset('Loading versions...');
            picker.element.style.display = versionLabel.style.display = custom ? 'none' : '';
            versionLabel.textContent = selected.dataset.port ? selected.textContent + ' version' : 'Minecraft version';
            coreStatus('');
            if (custom) {
                return;
            }
            try {
                var payload = await request('/api/client/software/' + encodeURIComponent(asked) + '/versions');
                if (ticket !== coreRequest || provider.value !== asked) {
                    return;
                }
                if (!payload.data.length) {
                    throw new Error('No versions available for ' + selected.textContent + '.');
                }
                picker.render(payload.data, payload.default_version, previewBuild);
            } catch (failure) {
                if (ticket === coreRequest) {
                    picker.reset('Versions unavailable');
                    coreStatus(failure.message, fillVersions);
                }
            }
        }

        async function loadProviders() {
            provider.disabled = true;
            coreStatus('Loading software...');
            try {
                var catalogue = await request('/api/client/software');
                if (!catalogue.data.length) {
                    throw new Error('No software available.');
                }
                provider.replaceChildren();
                catalogue.data.forEach(function (entry) {
                    var node = option(entry.id, entry.name);
                    node.title = entry.note || '';
                    if (entry.port) {
                        node.dataset.port = entry.port;
                    }
                    provider.appendChild(node);
                });
                provider.disabled = false;
                fillVersions();
            } catch (failure) {
                coreStatus(failure.message, loadProviders);
            }
        }

        function setMode() {
            var isPack = mode.value === 'modpack';
            picker.close();
            core.style.display = isPack ? 'none' : '';
            pack.style.display = isPack ? '' : 'none';
            errors.replaceChildren();
            updatePort();
            updateAction();
        }
        mode.addEventListener('change', setMode);

        var showPackWarning = function (plan) {
            warning.replaceChildren();
            if (!plan.needs_confirmation) {
                return;
            }
            var packWarning = notice('warning', plan.note || 'This pack has no server build.');
            var confirmLabel = element('label', 'flex items-center mt-3 text-sm text-neutral-200 cursor-pointer'
                + ' select-none');
            var confirmed = element('input', C.checkbox + ' mr-2');
            confirmed.type = 'checkbox';
            confirmed.id = 'hydra-pack-confirmed';
            confirmLabel.appendChild(confirmed);
            confirmLabel.appendChild(element('span', '', 'Install it anyway, accepting that some mods may stop'
                + ' the server from starting'));
            warning.appendChild(packWarning);
            warning.appendChild(confirmLabel);
            warning.style.display = '';
        };

        // Invalidate the previous plan and its confirmation before every dependent request.
        function resetPack(message, retryAction) {
            choice = null;
            retryPack.style.display = retryAction ? '' : 'none';
            retryPack.onclick = retryAction || null;
            warning.replaceChildren();
            warning.style.display = 'none';
            errors.replaceChildren();
            plan.textContent = message;
            plan.style.display = message ? '' : 'none';
            updateAction();
            return ++packRequest;
        }

        async function readPlan() {
            var ticket = resetPack('Reading the pack...');
            var selection = { source: packSource.value, projectId: results.value, fileId: packVersions.value };
            try {
                var reply = await request('/api/client/modpacks/plan', selection);
                if (ticket !== packRequest) {
                    return;
                }
                var found = reply.attributes;
                plan.textContent = found.project_name + ' ' + found.version_name + ' - Minecraft '
                    + found.minecraft + ', ' + found.loader + ' ' + found.loader_version + ', ' + found.mods
                    + ' file(s)' + (found.client_only ? (', ' + found.client_only + ' client-only left out')
                    : '') + (found.note && !found.needs_confirmation ? ('. ' + found.note) : '');
                showPackWarning(found);
                choice = { selection: selection, plan: found };
                updateAction();
            } catch (failure) {
                if (ticket === packRequest) {
                    resetPack(failure.message, readPlan);
                }
            }
        }

        async function loadPackVersions() {
            var ticket = resetPack('Loading versions...');
            packVersions.replaceChildren();
            try {
                var reply = await request('/api/client/modpacks/' + packSource.value + '/'
                    + encodeURIComponent(results.value) + '/versions');
                if (ticket !== packRequest) {
                    return;
                }
                reply.data.forEach(function (entry) {
                    var release = entry.attributes;
                    packVersions.appendChild(option(release.id, release.name + ' - MC '
                        + release.minecraft + ' ' + release.loader));
                });
                if (packVersions.value) {
                    readPlan();
                } else {
                    resetPack('No versions found for this pack.');
                }
            } catch (failure) {
                if (ticket === packRequest) {
                    resetPack(failure.message, loadPackVersions);
                }
            }
        }

        function resetSearch() {
            results.replaceChildren();
            packVersions.replaceChildren();
            resetPack('');
        }

        find.addEventListener('click', async function () {
            resetSearch();
            var ticket = resetPack('Searching...');
            try {
                var reply = await request('/api/client/modpacks/search?source=' + packSource.value + '&q='
                    + encodeURIComponent(packQuery.value));
                if (ticket !== packRequest) {
                    return;
                }
                reply.data.forEach(function (entry) {
                    var item = entry.attributes;
                    results.appendChild(option(item.id, item.title + ' - ' + (item.description || '').slice(0, 90)));
                });
                if (results.options.length === 1) {
                    results.selectedIndex = 0;
                    loadPackVersions();
                } else if (results.options.length) {
                    resetPack('Choose a pack to load its versions.');
                } else {
                    resetPack('No packs found.');
                }
            } catch (failure) {
                if (ticket === packRequest) {
                    resetPack(failure.message, function () { find.click(); });
                }
            }
        });
        packQuery.addEventListener('keydown', function (event) {
            if (event.key === 'Enter') {
                find.click();
            }
        });
        results.addEventListener('change', loadPackVersions);
        packVersions.addEventListener('change', readPlan);
        packSource.addEventListener('change', resetSearch);

        // Cancel first, the action second: the order their own dialogs use.
        view.addButton('Cancel', C.text, function () { view.close(); });
        var create = view.addButton('Create Server', null, async function () {
            errors.replaceChildren();
            var isPack = mode.value === 'modpack';
            if (saving || (isPack ? !choice : !coreReady)) {
                return;
            }
            var confirmed = warning.querySelector('#hydra-pack-confirmed');
            if (isPack && choice.plan.needs_confirmation && !(confirmed && confirmed.checked)) {
                fail(new Error('This pack has no server build. Tick the box to install it anyway.'));
                return;
            }
            if (![identifier, memory, cpus, disk, port].every(function (field) { return field.reportValidity(); })) {
                return;
            }
            var body = {
                id: identifier.value,
                name: name.value.trim(),
                memoryMb: Number(memory.value),
                diskMb: Number(disk.value),
                cpus: Number(cpus.value)
            };
            if (!port.disabled && port.value) {
                body.port = Number(port.value);
            }
            if (isPack) {
                body.modpack = choice.selection;
                body.confirmed = !!(confirmed && confirmed.checked);
            } else {
                body.provider = provider.value;
                body.version = version.value;
            }
            saving = true;
            updateAction();
            create.textContent = 'Creating...';
            try {
                await request(API, body);
                window.location.href = '/';
            } catch (failure) {
                saving = false;
                create.textContent = 'Create Server';
                updateAction();
                fail(failure);
            }
        }, true);

        // The catalogue is ours, not a list somebody has to keep in step by hand.
        if (!document.cookie.match(/(?:^|; )XSRF-TOKEN=/)) {
            fetch('/sanctum/csrf-cookie', { credentials: 'same-origin' }).catch(function () { });
        }
        provider.addEventListener('change', fillVersions);
        loadProviders();
        setMode();
        name.focus();
    }

    // ------------------------------------------------------------------ their alert, for a refusal

    function notice(kind, message) {
        var danger = kind === 'danger';
        var box = element('div', C.alert + ' ' + (danger ? C.alertDanger : C.alertWarning) + ' mt-4');
        var symbol = icon(danger ? ICON_DANGER : ICON_WARNING,
            C.alertIcon + ' ' + (danger ? C.alertIconDanger : C.alertIconWarning));
        symbol.style.flexShrink = '0';
        box.style.overflowWrap = 'anywhere';
        box.appendChild(symbol);
        box.appendChild(element('span', '', message));
        return box;
    }

    function showError(response) {
        return response.json().catch(function () { return {}; }).then(function (payload) {
            return detailOf(payload, 'request failed: ' + response.status);
        });
    }

    function human(bytes) {
        var units = ['B', 'KB', 'MB', 'GB', 'TB'];
        var value = bytes || 0;
        var unit = 0;
        while (value >= 1024 && unit < units.length - 1) {
            value /= 1024;
            unit++;
        }
        return (value >= 10 || unit === 0 ? Math.round(value) : value.toFixed(1)) + ' ' + units[unit];
    }

    // ------------------------------------------------------------------ the card on a server's Settings screen

    function serverIdInPath() {
        var match = window.location.pathname.match(/^\/server\/([^/]+)/);
        return match ? decodeURIComponent(match[1]) : null;
    }

    /** Their cards are styled-components; the only stable handle is the component name in the class list. */
    function cardWithTitle(text) {
        var cards = document.querySelectorAll('[class*="TitledGreyBox"][class*="StyledDiv-sc"]');
        for (var i = 0; i < cards.length; i++) {
            var title = cards[i].querySelector('[class*="TitledGreyBox"][class*="StyledP"]');
            if (title && title.textContent.trim().toLowerCase().indexOf(text.toLowerCase()) === 0) {
                return cards[i];
            }
        }
        return null;
    }

    /**
     * The one setting Pterodactyl's own screens have no room for: whether this server comes back by itself when the
     * core starts.
     *
     * <p>It is one of the core's startup variables (`AUTOSTART`), so it is written through the same endpoint the
     * Startup screen uses and shows up there too; the switch itself lives here, on the server's settings screen,
     * because that is where an operator looks for it. A server that is running when the core is updated or the
     * container is restarted is exactly the server somebody wants back.
     */
    function installAutostartCard() {
        var id = serverIdInPath();
        if (!id || document.getElementById('hydra-autostart-card')) {
            return;
        }
        var template = cardWithTitle('Reinstall Server') || cardWithTitle('Rename Server');
        if (!template) {
            return;
        }
        var card = template.cloneNode(true);
        card.id = 'hydra-autostart-card';
        var title = card.querySelector('[class*="TitledGreyBox"][class*="StyledP"]');
        if (title) {
            title.textContent = 'Start on boot';
        }
        var body = card.querySelector('[class*="TitledGreyBox"][class*="StyledDiv3"]') || card;
        body.innerHTML = '';
        var row = element('label', 'flex items-center cursor-pointer');
        var box = element('input', C.checkbox + ' mr-3');
        box.type = 'checkbox';
        box.id = 'hydra-autostart';
        row.appendChild(box);
        row.appendChild(element('span', 'text-sm', 'Start this server when the core starts'));
        body.appendChild(row);
        var note = element('p', C.help, '');
        body.appendChild(note);
        var describe = function () {
            return box.checked ? 'This server starts with the core.'
                : 'This server stays off until somebody starts it.';
        };
        var write = function (value) {
            note.textContent = 'Saving...';
            fetch(API + '/' + encodeURIComponent(id) + '/startup/variable', {
                method: 'POST',
                credentials: 'same-origin',
                headers: { 'Content-Type': 'application/json', Accept: 'application/json', 'X-XSRF-TOKEN': csrf() },
                body: JSON.stringify({ key: 'AUTOSTART', value: value ? 'true' : 'false' })
            }).then(function (response) {
                if (response.ok) {
                    note.textContent = describe();
                    return null;
                }
                return response.text().then(function (body) {
                    var payload = {};
                    try { payload = JSON.parse(body); } catch (ignored) { payload = {}; }
                    throw new Error(detailOf(payload, 'the setting was refused: ' + response.status));
                });
            }).catch(function (error) {
                box.checked = !value;
                note.textContent = String(error);
            });
        };
        box.addEventListener('change', function () {
            write(box.checked);
        });
        fetch(API + '/' + encodeURIComponent(id) + '/startup', {
            credentials: 'same-origin',
            headers: { Accept: 'application/json' }
        }).then(function (response) {
            return response.ok ? response.json() : { data: [] };
        }).then(function (payload) {
            var found = (payload.data || []).filter(function (item) {
                return item.attributes && item.attributes.env_variable === 'AUTOSTART';
            })[0];
            box.checked = !!(found && String(found.attributes.server_value) === 'true');
            note.textContent = describe();
        }).catch(function () {
            // A switch nobody could read is still a switch: the note stays empty until it is used.
        });
        template.parentNode.insertBefore(card, template.nextSibling);
    }
    function installDeleteCard() {
        var id = serverIdInPath();
        if (!admin() || !id || document.getElementById('hydra-delete-card')) {
            return;
        }
        buildDeleteCard(id);
    }

    /**
     * The card, built by cloning the two cards the screen already has, so its surface and its button are
     * theirs by construction. It needs no name of its own: the dialog reads the server's name when it opens,
     * which is also what keeps a rename from leaving the button demanding the old one.
     */
    function buildDeleteCard(id) {
        if (document.getElementById('hydra-delete-card')) {
            return;
        }
        var template = cardWithTitle('Reinstall Server') || cardWithTitle('Rename Server');
        if (!template) {
            return;
        }
        var card = template.cloneNode(true);
        card.id = 'hydra-delete-card';
        var title = card.querySelector('[class*="TitledGreyBox"][class*="StyledP"]');
        if (title) {
            title.textContent = 'Delete Server';
        }
        var body = card.querySelector('[class*="TitledGreyBox"][class*="StyledDiv3"]') || card;
        body.innerHTML = '';
        var text = element('p', 'text-sm', 'This stops the server, deletes its folder and everything in it,'
            + ' removes its schedules and everyone\'s access, and forgets it. Its backups stay unless you ask'
            + ' for them.');
        body.appendChild(text);

        // The button is theirs: a clone of the Reinstall button carries their classes, their hover, their
        // focus ring and their transition, and the clone has no React fiber, so our handler is the only one
        // it answers to.
        var row = element('div', 'mt-6 text-right');
        var source = template.querySelector('button');
        var button = source ? source.cloneNode(true) : document.createElement('button');
        button.textContent = 'Delete Server';
        button.setAttribute('type', 'button');
        button.addEventListener('click', function () {
            deleteServer({ id: id, after: '/' });
        });
        row.appendChild(button);
        body.appendChild(row);

        var link = element('p', 'text-xs text-neutral-400 mt-4');
        var anchor = element('a', '', 'Every server on this node');
        anchor.href = '/servers';
        anchor.setAttribute('style', 'color:#60a5fa');
        link.appendChild(anchor);
        body.appendChild(link);

        template.parentNode.insertBefore(card, template.nextSibling);
    }

        // ------------------------------------------------------------------ registration and invitations

    /**
     * The way in that Pterodactyl's sign-in screen has no link for.
     *
     * <p>An account can be made here, but only with an invitation code from an administrator, and their sign-in
     * screen knows nothing about it. A line under the form is all it takes, and it leads to the page that asks for
     * the code.
     */
    function installRegisterLink() {
        if (document.getElementById('hydra-register-link')) {
            return;
        }
        var form = document.querySelector('form[action*="login"], form#login, form');
        if (!form) {
            return;
        }
        var line = element('p', 'text-sm text-neutral-400 mt-6 text-center');
        line.id = 'hydra-register-link';
        line.appendChild(document.createTextNode('Have an invitation? '));
        var link = element('a', '', 'Create an account');
        link.href = '/register';
        link.setAttribute('style', 'color:#60a5fa');
        line.appendChild(link);
        form.parentNode.insertBefore(line, form.nextSibling);
    }

    /**
     * The invitation codes, in the section an administrator looks for them in.
     *
     * <p>One code, one account, and it stops working after it is used or when it expires. The codes are this core's
     * own; the account section is where somebody who may hand out access expects to find them.
     *
     * <p>The card is the account page's own: its ContentBox renders the title as ContentBox___StyledH and the body
     * as ContentBox___StyledDiv inside a wrapper that carries no class at all. Those compiled classes are the only
     * stable handles the page gives. Looking for the TitledGreyBox cards used elsewhere found nothing here, so no
     * invitation card was ever drawn.
     */
    function installInvitesCard() {
        var id = 'hydra-invites-card';
        if (!admin() || document.getElementById(id)) {
            return;
        }
        var bodyTemplate = document.querySelector('[class*="ContentBox___StyledDiv"]');
        var template = bodyTemplate ? bodyTemplate.parentNode : null;
        if (!template) {
            return;
        }
        var card = template.cloneNode(true);
        card.id = id;
        var title = card.querySelector('[class*="ContentBox___StyledH"]');
        if (title) {
            title.textContent = 'Invitation codes';
        }
        var body = card.querySelector('[class*="ContentBox___StyledDiv"]') || card;
        body.innerHTML = '';
        var note = element('p', C.help, 'One code, one account: it stops working after it is used or when it expires.');
        var row = element('div', 'mt-4 text-right');
        var make = element('button', C.button + ' ' + C.small, 'Hand out an invitation');
        make.type = 'button';
        row.appendChild(make);
        var list = element('div', 'mt-4');
        body.appendChild(note);
        body.appendChild(row);
        body.appendChild(list);
        var paint = function (codes) {
            list.innerHTML = '';
            if (!codes.length) {
                list.appendChild(element('p', C.help, 'No codes are waiting.'));
                return;
            }
            codes.forEach(function (invite) {
                var line = element('div', 'flex items-center justify-between border-t border-neutral-700 py-2 text-sm');
                var label = element('span', '', invite.code + '   ' + (invite.remaining_uses < 0 ? 'unlimited uses'
                    : invite.remaining_uses + ' use(s)') + '   ' + (invite.expires_at
                        ? 'expires ' + new Date(invite.expires_at).toLocaleDateString() : 'never expires')
                    + (invite.usable ? '' : '   spent or withdrawn'));
                var withdraw = element('button', C.button + ' ' + C.text + ' ' + C.small, 'Withdraw');
                withdraw.type = 'button';
                withdraw.addEventListener('click', function () {
                    fetch('/api/client/invites?code=' + encodeURIComponent(invite.code),
                        { method: 'DELETE', credentials: 'same-origin', headers: { 'X-XSRF-TOKEN': csrf() } })
                        .then(function () { load(); });
                });
                line.appendChild(label);
                line.appendChild(withdraw);
                list.appendChild(line);
            });
        };
        var load = function () {
            fetch('/api/client/invites', { credentials: 'same-origin', headers: { Accept: 'application/json' } })
                .then(function (response) { return response.json(); })
                .then(function (payload) {
                    paint((payload.data || []).map(function (item) {
                        return Object.assign({ code: item.attributes.code }, item.attributes);
                    }));
                })
                .catch(function () {
                    list.innerHTML = '';
                    list.appendChild(element('p', C.help, 'The codes could not be read.'));
                });
        };
        make.addEventListener('click', function () {
            make.disabled = true;
            fetch('/api/client/invites', {
                method: 'POST',
                credentials: 'same-origin',
                headers: { 'Content-Type': 'application/json', 'X-XSRF-TOKEN': csrf() },
                body: JSON.stringify({ max_uses: 1, expires_in_days: 7 })
            }).then(function () {
                make.disabled = false;
                load();
            }).catch(function () {
                make.disabled = false;
            });
        });
        load();
        template.parentNode.insertBefore(card, template.nextSibling);
    }
    // ------------------------------------------------------------------ the administration section

    function statCard(title, big, small) {
        var card = element('div', 'rounded bg-neutral-800 border border-neutral-700 p-4');
        card.appendChild(element('p', 'text-xs uppercase text-neutral-400', title));
        card.appendChild(element('p', 'text-2xl mt-1', big));
        card.appendChild(element('p', 'text-xs text-neutral-400 mt-1', small));
        return card;
    }

    function megabytes(bytes) {
        var value = Number(bytes || 0) / (1024 * 1024);
        return value >= 1024 ? (value / 1024).toFixed(2) + ' GiB' : value.toFixed(1) + ' MiB';
    }

    function adminTable(title, headers, rows) {
        var block = element('div', 'mt-8');
        block.appendChild(element('h2', 'text-lg', title));
        if (!rows.length) {
            block.appendChild(element('p', C.help, 'Nothing here yet.'));
            return block;
        }
        var table = element('table', 'w-full text-sm mt-2');
        var head = element('tr', 'text-left text-xs uppercase text-neutral-400');
        headers.forEach(function (label) { head.appendChild(element('th', 'py-2', label)); });
        table.appendChild(element('thead')).appendChild(head);
        var bodyElement = element('tbody');
        rows.forEach(function (cells) {
            var row = element('tr', 'border-t border-neutral-700');
            cells.forEach(function (value) { row.appendChild(element('td', 'py-2 pr-4', value)); });
            bodyElement.appendChild(row);
        });
        table.appendChild(bodyElement);
        block.appendChild(table);
        return block;
    }

    /**
     * The header's administration section: what this core runs and what it has handed out.
     *
     * <p>It is drawn inside the panel application, out of the interface's own dialog and classes, because that is the
     * only way for it to be part of it at all - their stylesheets are shipped inside their JavaScript, so a page of
     * ours could never share their look. The header stays theirs, the section stays where they put it, and this fills
     * it with the core's own numbers.
     */
    function adminScreen() {
        if (document.getElementById('hydra-admin-open')) {
            return;
        }
        fetch('/api/client/admin', { credentials: 'same-origin', headers: { Accept: 'application/json' } })
            .then(function (response) {
                return response.json().then(function (payload) {
                    if (!response.ok) {
                        throw new Error(detailOf(payload, 'the administration data could not be read: ' + response.status));
                    }
                    return payload;
                });
            })
            .then(function (data) {
                var view = dialog('Admin');
                view.panel.setAttribute('style', 'max-width:74rem;width:74rem');
                view.body.setAttribute('style', 'display:block;max-height:70vh;overflow-y:auto');
                var cards = element('div', 'grid grid-cols-2 md:grid-cols-4 gap-4');
                cards.appendChild(statCard('Servers', data.servers_running + ' running', data.servers_total + ' in total'));
                cards.appendChild(statCard('Databases',
                    data.databases_configured ? data.databases_total + ' allocated' : 'not configured',
                    data.databases_configured ? 'up to ' + data.databases_per_server + ' per server'
                        : 'set database.host in hydra-config.json'));
                cards.appendChild(statCard('Backups', data.backups_total + ' kept', megabytes(data.backup_bytes)));
                cards.appendChild(statCard('Accounts', data.accounts.length + ' accounts',
                    data.invites.length + ' invitation codes'));
                view.body.appendChild(cards);
                view.body.appendChild(adminTable('Servers',
                    ['Server', 'State', 'Software', 'Limits', 'Port', 'Start on boot'],
                    (data.servers || []).map(function (row) {
                        return [row.name + ' (' + row.id + ')', row.state, row.software || '-',
                            row.memory_mb + ' MB, ' + row.cpus + ' cores, '
                                + (row.disk_mb ? row.disk_mb + ' MB disk' : 'no disk limit'),
                            String(row.port), row.autostart ? 'yes' : 'no'];
                    })));
                view.body.appendChild(adminTable('Databases',
                    ['Database', 'Engine', 'Server', 'Endpoint', 'Username', 'Connections from'],
                    (data.databases || []).map(function (row) {
                        return [row.name, row.engine, row.server, row.endpoint, row.username, row.remote];
                    })));
                view.body.appendChild(adminTable('Accounts',
                    ['Username', 'Email', 'Role', 'Two-factor'],
                    (data.accounts || []).map(function (row) {
                        return [row.username + (row.owner ? ' (owner)' : ''), row.email || '-',
                            row.admin ? 'administrator' : 'user', row.two_factor ? 'yes' : 'no'];
                    })));
                view.body.appendChild(adminTable('Invitations',
                    ['Code', 'Uses left', 'Expires', 'Usable'],
                    (data.invites || []).map(function (row) {
                        return [row.code, row.uses_left < 0 ? 'unlimited' : String(row.uses_left),
                            row.expires_at ? new Date(row.expires_at).toLocaleString() : 'never',
                            row.usable ? 'yes' : 'spent or withdrawn'];
                    })));
                view.body.appendChild(adminTable('Recent activity',
                    ['When', 'Who', 'What', 'Where'],
                    (data.activity || []).map(function (row) {
                        return [new Date(row.when).toLocaleString(), row.actor || '-', row.description, row.server || '-'];
                    })));
                // AGPL section 13 asks the one who serves the program to offer its source to the people using it
                // remotely, and this is the screen that says what is running. The version comes from the core, so
                // the note names what is actually installed rather than what this file was written against.
                var licence = element('p', 'text-xs text-neutral-400 mt-6',
                    'HYDRA Core ' + (data.version || '') + ', under the GNU Affero General Public License v3.0. Source: ');
                var source = element('a', '', 'github.com/csgo228cheese-blip/hydra');
                source.href = 'https://github.com/csgo228cheese-blip/hydra';
                source.target = '_blank';
                source.rel = 'noreferrer';
                source.setAttribute('style', 'color:#60a5fa');
                licence.appendChild(source);
                licence.appendChild(document.createTextNode('.'));
                view.body.appendChild(licence);
                view.addButton('Close', C.text, function () { view.close(); });
            })
            .catch(function (error) {
                window.alert(String(error));
            });
    }
    // ------------------------------------------------------------------ databases

    /**
     * What the core can hand out as a database, each with the state of its own engine.
     *
     * <p>The list comes from the core, not from this file: it only offers engines that this configuration can
     * actually create, and a local one arrives with how far its fetch has got, which is what the bar below draws.
     */
    function loadEngines() {
        return fetch('/api/client/databases/engines', { headers: { Accept: 'application/json' }, credentials: 'same-origin' })
            .then(function (response) {
                if (!response.ok) {
                    throw new Error('the database engines could not be read: ' + response.status);
                }
                return response.json();
            })
            .then(function (payload) {
                return payload.data || [];
            });
    }

    /**
     * Their "New Database" dialog, with the one field they have no room for: which engine serves it.
     *
     * <p>An engine that has to be fetched is fetched once, by the core, while this dialog shows how far it has got;
     * the create is then sent again and the dialog closes. Nothing about the download is repeated per database, and
     * the bar is the core's own progress rather than a guess made here.
     */
    function newDatabase(serverIdValue) {
        loadEngines().then(function (engines) {
            if (!engines.length) {
                window.alert('This panel has no database engine it can create.');
                return;
            }
            var view = dialog('Create Database');
            var name = element('input', C.input);
            name.placeholder = 'world';
            var engine = element('select', C.select);
            engines.forEach(function (candidate) {
                var option = element('option', '', candidate.name + (candidate.ready ? '' : ' (fetched on demand)'));
                option.value = candidate.id;
                engine.appendChild(option);
            });
            var note = element('p', C.help, engines[0].note || '');
            var bar = element('div', 'mt-6');
            bar.style.display = 'none';
            var track = element('div', 'w-full rounded overflow-hidden');
            track.setAttribute('style', 'height:6px;background:#374151');
            var fill = element('div', 'h-full');
            fill.setAttribute('style', 'width:0%;height:100%;background:#22d3ee;transition:width 200ms linear');
            track.appendChild(fill);
            var progressText = element('p', C.help, '');
            bar.appendChild(track);
            bar.appendChild(progressText);

            view.body.appendChild(element('label', C.label, 'Name'));
            view.body.appendChild(name);
            view.body.appendChild(element('label', C.label + ' mt-6', 'Engine'));
            view.body.appendChild(engine);
            view.body.appendChild(note);
            view.body.appendChild(bar);

            var chosen = function () {
                return engines.filter(function (candidate) { return candidate.id === engine.value; })[0] || engines[0];
            };
            engine.addEventListener('change', function () {
                note.textContent = chosen().note || '';
                bar.style.display = 'none';
            });

            var polling = null;
            var stopPolling = function () {
                if (polling) {
                    window.clearInterval(polling);
                    polling = null;
                }
            };
            var say = function (text, danger) {
                note.textContent = text;
                note.setAttribute('style', danger ? 'color:#f87171' : '');
            };
            var showProgress = function (state) {
                var total = state.total_bytes || 0;
                var received = state.received_bytes || 0;
                var percent = total > 0 ? Math.min(99, Math.round(received * 100 / total)) : 0;
                fill.style.width = percent + '%';
                progressText.textContent = 'Fetching the engine once, for every database on it: '
                    + Math.round(received / (1024 * 1024)) + ' MB of about ' + Math.round(total / (1024 * 1024)) + ' MB';
            };

            var send = function () {
                if (!name.value.trim()) {
                    say('A database needs a name.', true);
                    return;
                }
                fetch(API + '/' + encodeURIComponent(serverIdValue) + '/databases', {
                    method: 'POST',
                    credentials: 'same-origin',
                    headers: { 'Content-Type': 'application/json', Accept: 'application/json', 'X-XSRF-TOKEN': csrf() },
                    body: JSON.stringify({ database: name.value.trim(), engine: engine.value })
                }).then(function (response) {
                    return response.text().then(function (body) {
                        var payload = {};
                        try { payload = body ? JSON.parse(body) : {}; } catch (ignored) { payload = {}; }
                        if (response.status === 200) {
                            stopPolling();
                            view.close();
                            window.location.reload();
                            return;
                        }
                        if (response.status === 202 && payload.state === 'fetching') {
                            bar.style.display = 'block';
                            showProgress(payload);
                            if (!polling) {
                                polling = window.setInterval(check, 800);
                            }
                            return;
                        }
                        stopPolling();
                        say(detailOf(payload, 'the database could not be created: ' + response.status), true);
                    });
                }).catch(function (error) {
                    stopPolling();
                    say(String(error), true);
                });
            };

            var check = function () {
                loadEngines().then(function (current) {
                    var selected = current.filter(function (candidate) { return candidate.id === engine.value; })[0];
                    if (!selected) {
                        return;
                    }
                    if (selected.state === 'fetching') {
                        showProgress(selected);
                        return;
                    }
                    stopPolling();
                    bar.style.display = 'none';
                    if (selected.state === 'failed') {
                        say('The engine could not be fetched: ' + (selected.error || 'see the console'), true);
                        return;
                    }
                    send();
                }).catch(function (error) {
                    stopPolling();
                    say(String(error), true);
                });
            };

            view.addButton('Cancel', C.text, function () {
                stopPolling();
                view.close();
            });
            view.addButton('Create Database', '', function () {
                send();
            });
            name.focus();
        }).catch(function (error) {
            window.alert(String(error));
        });
    }

    /**
     * Their "New Database" button, replaced by a clone that opens the dialog above.
     *
     * <p>The clone is theirs down to the classes and, having no React fiber, answers only to this handler. React
     * re-renders the original back on some screens, and the observer below replaces it again.
     */
    function bindDatabaseButton() {
        var id = serverIdInPath();
        if (!id) {
            return;
        }
        var buttons = document.querySelectorAll('button');
        for (var i = 0; i < buttons.length; i++) {
            var source = buttons[i];
            var label = (source.textContent || '').trim();
            if ((label === 'New Database' || label === 'Create Database') && !source.dataset.hydraDatabase) {
                var clone = source.cloneNode(true);
                clone.dataset.hydraDatabase = '1';
                clone.addEventListener('click', function (event) {
                    event.preventDefault();
                    newDatabase(id);
                });
                source.parentNode.replaceChild(clone, source);
                return;
            }
        }
    }
    /**
     * The "New Server" button, which belongs on the list of servers and nowhere else.
     *
     * <p>The interface is one document: following a server from the list re-renders the page that is already
     * there instead of loading a new one. A button written into the document for the list therefore stayed on
     * screen over a console, a file browser and a settings page - a floating button on every screen an operator
     * opened. So it follows the route: drawn while the address is the list and taken away the moment it is not.
     */
    function installNewServerButton() {
        var existing = document.getElementById('hydra-new-server');
        if (window.location.pathname !== '/' || !admin()) {
            if (existing) {
                existing.parentNode.removeChild(existing);
            }
            return;
        }
        if (existing) {
            return;
        }
        if (!document.getElementById('hydra-new-server-style')) {
            var style = element('style', '');
            style.id = 'hydra-new-server-style';
            style.textContent = '.hydra-link{position:fixed;right:1rem;bottom:1rem;z-index:30;'
                    + 'background:#2563eb;color:#fff;padding:.6rem 1rem;border-radius:.35rem;border:0;'
                    + "font:600 .9rem 'IBM Plex Sans',system-ui,sans-serif;text-decoration:none;"
                    + 'cursor:pointer;box-shadow:0 4px 12px rgba(0,0,0,.4)}'
                    + '.hydra-link:hover{background:#1d4ed8}';
            document.head.appendChild(style);
        }
        var button = element('button', 'hydra-link', '+ New Server');
        button.type = 'button';
        button.id = 'hydra-new-server';
        button.addEventListener('click', function (event) {
            event.preventDefault();
            newServer();
        });
        document.body.appendChild(button);
    }
    // ------------------------------------------------------------------ file editor encoding

    /**
     * The character set the file editor reads and writes, chosen next to its Save button.
     *
     * <p>The panel's own editor always speaks UTF-8 to the browser: the core sends it the decoded text and gets
     * text back to encode. A file written in another character set therefore has to be named, or it is shown as
     * mojibake and saved as bytes of the wrong set. The choice is kept for each file in the browser's local
     * storage - UTF-8 until something else is picked - and travels to the core as the `encoding` query parameter
     * of the two requests the compiled editor makes. The bundle is not ours to rebuild, so the parameter is
     * added as each of those requests is opened.
     */
    var ENCODINGS = [
        { id: 'utf-8', label: 'UTF-8' },
        { id: 'utf-8-bom', label: 'UTF-8 with BOM' },
        { id: 'ascii', label: 'ASCII' },
        { id: 'windows-1251', label: 'Windows-1251' },
        { id: 'windows-1252', label: 'Windows-1252' },
        { id: 'iso-8859-1', label: 'ISO-8859-1' },
        { id: 'koi8-r', label: 'KOI8-R' },
        { id: 'ibm866', label: 'IBM866' },
        { id: 'utf-16le', label: 'UTF-16 LE' },
        { id: 'utf-16be', label: 'UTF-16 BE' }
    ];
    var DEFAULT_ENCODING = 'utf-8';
    /** What the select on the open editor page says; reads take the stored value for the file instead. */
    var encodingChoice = DEFAULT_ENCODING;

    function sameEncoding(value) {
        for (var i = 0; i < ENCODINGS.length; i++) {
            if (ENCODINGS[i].id === value) {
                return value;
            }
        }
        return DEFAULT_ENCODING;
    }

    function encodingLabel(id) {
        for (var i = 0; i < ENCODINGS.length; i++) {
            if (ENCODINGS[i].id === id) {
                return ENCODINGS[i].label;
            }
        }
        return id;
    }

    /** Where the editor is and which file has it open; a new file has no name yet, so its key is the folder. */
    function editorLocation() {
        var match = /^\/server\/([^/]+)\/files\/(edit|new)(?:\/|$)/.exec(window.location.pathname);
        if (!match) {
            return null;
        }
        var hash = window.location.hash || '';
        var file = hash.charAt(0) === '#' ? hash.substring(1) : hash;
        try {
            file = decodeURIComponent(file);
        } catch (ignored) {
            // A hash that is not valid percent-encoding is still the path the interface opened.
        }
        var server = decodeURIComponent(match[1]);
        return {
            server: server,
            action: match[2],
            file: file,
            key: match[2] === 'new' ? '\u0000new:' + file : file.replace(/^\/+/, '')
        };
    }

    function encodingStorageKey(server, key) {
        return 'hydra-file-encoding:' + server + ':' + key;
    }

    function storedEncoding(server, key) {
        try {
            return sameEncoding(window.localStorage.getItem(encodingStorageKey(server, key)));
        } catch (ignored) {
            return DEFAULT_ENCODING;
        }
    }

    function storeEncoding(server, key, encoding) {
        try {
            window.localStorage.setItem(encodingStorageKey(server, key), encoding);
        } catch (ignored) {
            // Private mode or a full store: the choice still holds for this page.
        }
    }

    function queryValue(url, wanted) {
        var query = url.indexOf('?') >= 0 ? url.substring(url.indexOf('?') + 1) : '';
        var parts = query.split('&');
        for (var i = 0; i < parts.length; i++) {
            var pair = parts[i].split('=');
            if (decodeURIComponent(pair[0]) === wanted) {
                return decodeURIComponent((pair.slice(1).join('=') || '').replace(/\+/g, ' '));
            }
        }
        return '';
    }

    /**
     * Adds the encoding to the editor's read and write requests as they are opened.
     *
     * <p>A read asks for what is stored for that file (UTF-8 unless somebody chose otherwise); a write asks for
     * the select's current choice and records it for the file it wrote, so the page the editor navigates to
     * after creating a file reads it back in the same character set.
     */
    function patchEditorRequests() {
        var open = XMLHttpRequest.prototype.open;
        XMLHttpRequest.prototype.open = function (method, url) {
            var args = Array.prototype.slice.call(arguments);
            var text = String(url);
            var match = /\/api\/client\/servers\/([^/]+)\/files\/(contents|write)(?:\?|$)/.exec(text);
            if (match) {
                var server = decodeURIComponent(match[1]);
                var kind = match[2];
                var file = queryValue(text, 'file').replace(/^\/+/, '');
                var encoding = kind === 'write' ? sameEncoding(encodingChoice) : storedEncoding(server, file);
                if (kind === 'write') {
                    storeEncoding(server, file, encoding);
                }
                args[1] = text + (text.indexOf('?') >= 0 ? '&' : '?') + 'encoding=' + encodeURIComponent(encoding);
            }
            return open.apply(this, args);
        };
    }

    /**
     * The editor's own action row - the character-set picker of the file, and Save Content or Create File - or
     * null when the screen has none (the error a wrong encoding produces has no action row at all).
     *
     * <p>Found by the buttons' text and by the mode select that shares the row, inside the page content: the
     * create-file dialog has a button with the same text, but no select and no page around it.
     */
    function editorActionRow() {
        var buttons = document.querySelectorAll('button');
        for (var i = 0; i < buttons.length; i++) {
            var label = (buttons[i].textContent || '').trim();
            if (label !== 'Save Content' && label !== 'Create File') {
                continue;
            }
            var row = buttons[i].parentElement;
            if (row && row.querySelector('select') && row.closest('[class*="ContentContainer"]')) {
                return row;
            }
        }
        return null;
    }

    function installFileEditorEncoding() {
        var where = editorLocation();
        var existing = document.getElementById('hydra-encoding');
        if (!where) {
            if (existing) {
                existing.parentNode.removeChild(existing);
            }
            return;
        }
        var route = window.location.pathname + window.location.hash;
        var row = editorActionRow();
        // Next to the mode select and the Save button when the editor has them; at the top of the page content
        // when it does not - the error screen is where choosing the right encoding matters most.
        var page = row ? null : document.querySelector('[class*="ContentContainer"]');
        var holder = row || page;
        if (!holder) {
            return;
        }
        if (existing && existing.getAttribute('data-route') === route && existing.parentElement === holder) {
            return;
        }
        if (existing) {
            existing.parentNode.removeChild(existing);
        }
        var chosen = storedEncoding(where.server, where.key);
        encodingChoice = chosen;
        var bar = element('div', '');
        bar.id = 'hydra-encoding';
        bar.setAttribute('data-route', route);
        bar.setAttribute('style', row
                ? 'display:flex;align-items:center;gap:.5rem;margin:0 1rem 0 0;font-size:.8rem;color:#9ca3af'
                : 'display:flex;align-items:center;gap:.75rem;margin:1rem 0;font-size:.85rem;color:#9ca3af');
        var caption = element('label', '', row ? 'Encoding' : 'File encoding');
        caption.setAttribute('for', 'hydra-encoding-select');
        var select = element('select', '');
        select.id = 'hydra-encoding-select';
        select.setAttribute('style', 'background:#1f2937;color:#e5e7eb;border:1px solid #374151;'
                + 'border-radius:.25rem;padding:.4rem .6rem;font-size:.8rem');
        select.title = 'Files are read and written in this character set; another one re-reads the file from disk';
        ENCODINGS.forEach(function (encoding) {
            var option = element('option', '', encoding.label);
            option.value = encoding.id;
            select.appendChild(option);
        });
        select.value = chosen;
        select.addEventListener('change', function () {
            var wanted = sameEncoding(select.value);
            if (where.action === 'new') {
                encodingChoice = wanted;
                storeEncoding(where.server, where.key, wanted);
                return;
            }
            if (!window.confirm('Re-read this file as ' + encodingLabel(wanted) + '? Unsaved changes are lost.')) {
                select.value = chosen;
                return;
            }
            encodingChoice = wanted;
            storeEncoding(where.server, where.key, wanted);
            window.location.reload();
        });
        bar.appendChild(caption);
        bar.appendChild(select);
        if (row) {
            row.insertBefore(bar, row.firstChild);
        } else {
            var note = element('span', '', where.action === 'new'
                    ? 'The file is written in this encoding; UTF-8 is the default.'
                    : 'Choose the encoding this file was saved in.');
            note.setAttribute('style', 'color:#6b7280');
            bar.appendChild(note);
            page.insertBefore(bar, page.firstChild);
        }
    }

    patchEditorRequests();
    // ------------------------------------------------------------------ an installer screen that goes stale

    /**
     * Reloads the screen when an installation it says is running has ended.
     *
     * <p>The interface fetches a server once and shows "Running Installer" - or "Installing" on its dashboard
     * card - for as long as that answer says installing. It would ask again only on a console event that this
     * core does not send, and the console is not even connected on that screen, so an operator who opens a
     * server right after creating it waits for ever. While such a screen is visible, its server is asked about
     * every couple of seconds and the page is reloaded as soon as the install is over, whether it finished or
     * failed.
     */
    var installWatchTimer = null;
    var installReloading = false;

    function installingOnScreen() {
        var ids = [];
        var text = document.body.innerText || '';
        // Two ways the interface says it: the full "Running Installer" screen (any server tab but the console for an
        // administrator, and every tab for everybody else), and the warning strip over the console itself.
        var runningInstaller = text.indexOf('Running Installer') >= 0
                || text.indexOf('running its installation process') >= 0;
        if (window.location.pathname.indexOf('/server/') === 0) {
            var parts = window.location.pathname.split('/');
            var server = parts.length >= 3 ? decodeURIComponent(parts[2]) : '';
            if (server && runningInstaller) {
                ids.push(server);
            }
            return ids;
        }
        if (window.location.pathname !== '/') {
            return ids;
        }
        var cards = document.querySelectorAll('a[href^="/server/"]');
        for (var i = 0; i < cards.length; i++) {
            if ((cards[i].textContent || '').indexOf('Installing') < 0) {
                continue;
            }
            var href = cards[i].getAttribute('href');
            var id = decodeURIComponent(href.substring('/server/'.length).split('/')[0]);
            if (id && ids.indexOf(id) < 0) {
                ids.push(id);
            }
        }
        return ids;
    }

    function stopInstallWatch() {
        if (installWatchTimer !== null) {
            window.clearInterval(installWatchTimer);
            installWatchTimer = null;
        }
    }

    function watchInstalling() {
        if (installReloading) {
            return;
        }
        if (!installingOnScreen().length) {
            stopInstallWatch();
            return;
        }
        if (installWatchTimer !== null) {
            return;
        }
        var ping = function () {
            var ids = installingOnScreen();
            if (!ids.length) {
                stopInstallWatch();
                return;
            }
            ids.forEach(function (id) {
                fetch(API + '/' + encodeURIComponent(id), {
                    credentials: 'same-origin',
                    headers: { Accept: 'application/json' }
                }).then(function (response) {
                    return response.ok ? response.json() : null;
                }).then(function (payload) {
                    var attributes = payload && payload.attributes;
                    // A different server finishing its install must not discard an open form.
                    if (attributes && attributes.status !== 'installing'
                            && !document.querySelector('[role="dialog"]') && installingOnScreen().includes(id)) {
                        stopInstallWatch();
                        installReloading = true;
                        window.location.reload();
                    }
                }).catch(function () {
                    // Nothing answered yet: the next tick asks again.
                });
            });
        };
        installWatchTimer = window.setInterval(ping, 2000);
        ping();
    }

    // ------------------------------------------------------------------ changing a server's port

    /**
     * A "Change Port" button on every allocation row of the Network screen, and the dialog behind it.
     *
     * <p>The interface's Network screen adds and releases ports and moves the primary flag between them, but it
     * has no control for changing a port number: upstream leaves that to the hosting administrator's node
     * allocations. This core owns its ports, so the operator can move one here. The old number is free at once,
     * the files that carry it follow, and a running server takes the new number on its next restart.
     */
    function installPortEditor() {
        var match = window.location.pathname.match(/^\/server\/([^/]+)\/network\/?$/);
        if (!match) {
            return;
        }
        var server = decodeURIComponent(match[1]);
        // Their rows are styled-components; "AllocationRow__Label" is the component name the label renders with.
        var labels = document.querySelectorAll('[class*="AllocationRow__Label"]');
        for (var i = 0; i < labels.length; i++) {
            var label = labels[i];
            if ((label.textContent || '').trim() !== 'Port') {
                continue;
            }
            var portBox = label.parentElement;
            var code = portBox ? portBox.querySelector('code') : null;
            var port = code ? (code.textContent || '').trim() : '';
            if (!/^\d+$/.test(port)) {
                continue;
            }
            var row = portBox.parentElement ? portBox.parentElement.parentElement : null;
            var actions = row ? row.lastElementChild : null;
            if (!actions) {
                continue;
            }
            var previous = actions.querySelector('[data-hydra-port-edit]');
            if (previous && previous.dataset.hydraPortEdit === port && previous.dataset.server === server) {
                continue;
            }
            if (previous) {
                previous.remove();
            }
            // The bundled row gives all actions 12rem. Give the extra button its own space,
            // letting notes shrink on desktop and the actions wrap on narrow screens.
            Object.assign(actions.style, {
                width: 'auto', maxWidth: '100%', flexShrink: '0', flexWrap: 'wrap', rowGap: '.5rem',
                whiteSpace: 'nowrap', marginLeft: 'auto', paddingLeft: '.75rem'
            });
            var notes = actions.previousElementSibling;
            if (notes) {
                notes.style.minWidth = '0';
            }
            var edit = element('button', C.button + ' ' + C.text + ' ' + C.small);
            edit.type = 'button';
            edit.textContent = 'Change Port';
            edit.setAttribute('aria-label', 'Change Port ' + port);
            edit.setAttribute('data-hydra-port-edit', port);
            edit.dataset.server = server;
            addPortButton(edit, server, port);
            actions.insertBefore(edit, actions.firstChild);
        }
    }

    function addPortButton(button, server, port) {
        button.addEventListener('click', function () {
            changePort(server, port);
        });
    }

    function changePort(server, port) {
        var view = dialog('Change Port ' + port);
        view.pinTitle();
        view.body.appendChild(element('p', 'mt-4', 'Restart a running server to apply a new primary port. '
            + 'Only ports forwarded by the host are reachable from outside.'));
        var label = element('label', C.label + ' mt-6', 'Port');
        label.setAttribute('for', 'hydra-new-port');
        view.body.appendChild(label);
        var input = element('input', C.input);
        input.id = 'hydra-new-port';
        input.type = 'number';
        input.min = 1;
        input.max = 65535;
        input.value = port;
        input.autocomplete = 'off';
        view.body.appendChild(input);
        var errors = element('div');
        errors.setAttribute('role', 'alert');
        view.body.appendChild(errors);

        view.addButton('Cancel', C.text, function () { view.close(); });
        var save = view.addButton('Save Port', null, function (button) {
            errors.innerHTML = '';
            var wanted = Number(input.value);
            if (!Number.isInteger(wanted) || wanted < 1 || wanted > 65535) {
                errors.appendChild(notice('danger', 'The port must be a number between 1 and 65535.'));
                return;
            }
            if (wanted === Number(port)) {
                view.close();
                return;
            }
            button.disabled = true;
            fetch(API + '/' + encodeURIComponent(server) + '/network/allocations/' + encodeURIComponent(port), {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json', 'X-XSRF-TOKEN': csrf() },
                body: JSON.stringify({ port: wanted })
            }).then(function (response) {
                if (response.ok) {
                    window.location.reload();
                    return null;
                }
                return showError(response).then(function (message) {
                    throw new Error(message);
                });
            }).catch(function (failure) {
                errors.appendChild(notice('danger', failure.message));
                button.disabled = false;
            });
        });
        input.addEventListener('keydown', function (event) {
            if (event.key === 'Enter' && !save.disabled) {
                save.click();
            }
        });
        input.focus();
        input.select();
    }

    // ------------------------------------------------------------------ wiring

    function bind() {
        installNewServerButton();
        installDeleteCard();
        installAutostartCard();
        installFileEditorEncoding();
        installPortEditor();
        watchInstalling();
        if (window.location.pathname.indexOf("/auth/login") === 0) {
            installRegisterLink();
        }
        if (window.location.pathname.indexOf("/account") === 0) {
            installInvitesCard();
        }
        bindDatabaseButton();
        if (new URLSearchParams(window.location.search).has('hydra-admin')) {
            adminScreen();
        }
    }

    window.hydraNewServer = newServer;
    window.hydraDeleteServer = deleteServer;

    new MutationObserver(bind).observe(document.body, { childList: true, subtree: true });
    // Back and forward change the address without touching the page's elements first, so the button is looked at
    // then too, not only when the interface re-renders. The file editor also moves by hash, from one file to the
    // next, which the observer alone can miss when the screen renders the same way.
    window.addEventListener('popstate', function () {
        installNewServerButton();
        installFileEditorEncoding();
        installPortEditor();
    });
    window.addEventListener('hashchange', installFileEditorEncoding);
    bind();
    // A link to the screen this dialog replaced: /new-server sends the browser here with this on the query.
    if (new URLSearchParams(window.location.search).has('new-server')) {
        newServer();
    }
})();
