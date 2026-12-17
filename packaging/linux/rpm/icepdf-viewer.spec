# The rpm: the same files the deb carries, taken from the deb's layout (packaging/build.gradle, debRoot).
# @TOKENS@ are filled in by the linuxRpm task.

# the files are installed as they are: no stripping, debug packages or build-id links
%global debug_package %{nil}
%global __os_install_post %{nil}
%global _build_id_links none
# The libraries the package needs come from its native code's sonames (libgtk-3.so.0()(64bit)...), which
# resolve on any rpm distribution whatever its package names, except those the package carries itself.
%global __requires_exclude ^(@BUNDLED_LIBS@)\\(
AutoProv: no

Name:      @NAME@
Version:   @VERSION@
Release:   1
Summary:   View, annotate, fill in and sign PDF documents
License:   Apache-2.0
URL:       @HOMEPAGE@
Packager:  icepdf <@MAINTAINER@>

%description
icepdf Viewer is a desktop PDF viewer built on the icepdf rendering
library. It views, searches and prints PDF documents, adds and edits
annotations, fills in forms, and signs documents and checks their
signatures.

The package carries its own Java runtime: no Java installation is needed.

%install
mkdir -p %{buildroot}
cp -a @ROOT@/opt @ROOT@/usr %{buildroot}/
rm -rf %{buildroot}/usr/share/doc
install -D -m 0644 @LICENSE@ %{buildroot}/usr/share/licenses/%{name}/LICENSE

%files
%license /usr/share/licenses/%{name}/LICENSE
/opt/%{name}
/usr/bin/%{name}
/usr/share/applications/@APP_ID@.desktop
/usr/share/metainfo/@APP_ID@.metainfo.xml
/usr/share/icons/hicolor/*/apps/@APP_ID@.*
