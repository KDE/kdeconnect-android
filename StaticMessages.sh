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
	# drop obsolete messages, as Babel cannot parse them -- see:
	# https://github.com/python-babel/babel/issues/206
	# https://github.com/python-babel/babel/issues/566
	find "$podir" -name '*.po' -exec msgattrib --no-obsolete -o {} {} \;

	# Return early if we got no .po files at all
	if ! ls "$podir"/*.po > /dev/null 2>&1; then
		echo "No .po files in $podir, not importing translations"
		return 1
	fi
	# Delete all translations before importing, so that a language whose .po file was removed doesn't stay forever
	for xml in src/main/res/values-*/strings.xml; do
		[[ $xml =~ /values-[a-z]{2,3}(-r[A-Z]{2})?/strings\.xml$ ]] && rm "$xml"
	done
	if ! ANSI_COLORS_DISABLED=1 a2po import --ignore-fuzzy --android src/main/res/ --gettext "$podir"; then
		# Restore previous translations if a2po import failed, to not commit only the deletion
		git checkout -- src/main/res
		return 1
	fi
}

