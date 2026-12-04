#!/usr/bin/env bash

# The name of catalog we create (without the.pot extension), sourced from the scripty scripts
FILENAME="kdeconnect-android"

function export_pot_file # First parameter will be the path of the pot file we have to create, includes $FILENAME
{
	potfile=$1
	mkdir outdir
	ANSI_COLORS_DISABLED=1 a2po export --android src/main/res/ --gettext outdir
	mv outdir/template.pot "$potfile"
	rm -rf outdir
}

function import_po_files # First parameter will be a path that will contain several .po files with the format LANG.po
{
	podir=$1
	# Android doesn't support languages with an @
	find "$podir" -type f -name "*@*.po" -delete
	# Some teams don't merge their .po files with the template (no-auto-merge), so do it here.
	# Fuzzy messages are dropped first, so that missing or fuzzy string-array items fall back to
	# English instead of producing arrays with a different number of items than the original.
	template=$(mktemp --suffix=.pot)
	export_pot_file "$template"
	find "$podir" -name '*.po' -exec sh -c 'msgattrib --no-obsolete --no-fuzzy -o "$1" "$1" && msgmerge --quiet --no-fuzzy-matching -o "$1" "$1" "$2"' sh {} "$template" \;
	rm -f "$template"
	# drop obsolete messages, as Babel cannot parse them -- see:
	# https://github.com/python-babel/babel/issues/206
	# https://github.com/python-babel/babel/issues/566
	find "$podir" -name '*.po' -exec msgattrib --no-obsolete -o {} {} \;

	# Return early if we got no .po files at all
	if ! ls "$podir"/*.po > /dev/null 2>&1; then
		echo "No .po files in $podir, not importing translations"
		return 1
	fi
	echo "Found .po files for: $(cd "$podir" && ls *.po | sed 's/\.po$//' | tr '\n' ' ')"
	# Delete all translations before importing, so that a language whose .po file was removed doesn't stay forever
	# Only language folders (e.g. values-ca, values-ast, values-pt-rBR), not values-land, values-v27...
	for xml in src/main/res/values-*/strings.xml; do
		[[ $xml =~ /values-[a-z]{2,3}(-r[A-Z]{2})?/strings\.xml$ ]] && rm "$xml"
	done
	ANSI_COLORS_DISABLED=1 a2po import --ignore-fuzzy --android src/main/res/ --gettext "$podir"
	a2po_exit_code=$?
	echo "a2po import exit code: $a2po_exit_code"
	# a2po also exits with 1 when it only prints warnings (e.g. about plurals), so we ignore that one
	if [ $a2po_exit_code -ne 0 ] && [ $a2po_exit_code -ne 1 ]; then
		# Restore previous translations if a2po import failed, to not commit only the deletion
		echo "Restoring all previous translations with git checkout, because a2po import failed"
		git checkout -- src/main/res
		return 1
	fi
	removed=$(git ls-files --deleted -- src/main/res)
	echo "Translations removed because their .po file no longer exists: ${removed:-none}"
}

